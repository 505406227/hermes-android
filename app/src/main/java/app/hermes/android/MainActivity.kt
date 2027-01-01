package app.hermes.android

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWindowAppearance
import app.hermes.android.designsystem.resolveHermesWindowAppearance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/** 插话气泡的无障碍与样式标记（Part.Note 只作 UI 标记，不进 plainText） */
internal const val INTERJECT_LABEL = "插话"

/**
 * 401 是否应该处理（P1-6）：只有“请求发起时的登录代际就是当前代际”且仍登录才处理。
 * 旧请求（fetchTitle/adopt/retryHistory/stop/steer/approval…）在重新登录后才返回的 401
 * 必须被丢弃，否则刚恢复的会话又被清空、用户被再踢回登录页。
 */
internal fun nativePreSubmitRefusalMessage(
    error: Exception,
    chatUnavailable: Boolean,
): String =
    when {
        chatUnavailable -> "这个 Bot 暂时无法回复"
        error is NativeAttachmentInvalid -> "请重新选择附件"
        error is FirstPhoneInputChanged -> error.message ?: "会话已变化，请核对原稿"
        error is FirstTurnMismatch -> error.message?.takeIf(String::isNotBlank) ?: "请重新选择模型"
        error is ReferenceUnavailable -> "请重新选择引用的会话"
        error is ProjectOpeningError -> "请重新选择项目"
        else -> "消息未发出，草稿已保留"
    }

internal fun shouldHandle401(
    genAtRequest: Int,
    currentGeneration: Int,
    logged: Boolean,
): Boolean = logged && genAtRequest == currentGeneration

/** Take the snapshot, stage the composer and compensate a failed commit under the same account writer. */
internal fun SessionState.commitDraftSessionSend(
    prefs: SharedPreferences,
    fromQueue: Boolean,
    persist: ((SharedPreferences.Editor) -> Unit) -> Boolean,
): Boolean {
    val owner = ChatPreferences.of(prefs)
    return owner.writing {
        val previous = owner.peekDraftRaw() ?: if (owner.contains(KEY_DRAFT)) owner.all[KEY_DRAFT] else null
        var staged: String? = null
        val committed =
            persist { editor ->
                if (owner.ownsDraftEditor(editor)) staged = owner.stagedString(editor, KEY_DRAFT)
            }
        // Refusing a slot or a backup never stages an editor. Never rewind another writer's table.
        if (!committed && staged != null) {
            rollbackDraftSessionSend(owner, this, fromQueue, previous, restoreDraftTable = owner.peekDraftRaw() == staged)
        }
        committed
    }
}

internal fun WorkspacePersistenceCoordinator.findSubmissionDraft(
    profile: String?,
    key: String,
    body: String,
    files: List<ComposerAttachment>,
    model: FirstTurnModel?,
): PendingDraft? = loadDrafts().singleOrNull { it.native && it.matchesPayload(profile, key, body, files, model) }

/** A pre-restore index merge can retain a different receipt even when its commit succeeds. */
internal fun PendingDraft.transferredToSession(
    sid: String?,
    rows: List<SavedSession>,
): Boolean {
    if (botProfile.isNullOrBlank() || sid.isNullOrBlank()) return false
    val row = rows.singleOrNull { it.ownsSubmission(this) } ?: return false
    val pending = row.nativePending ?: return false
    return row.sid == sid &&
        !row.localArchive &&
        matchesPayload(row.botProfile, createKey, row.pendingText.orEmpty(), pending.returnedAttachments(), pending.firstTurn)
}

internal fun PendingDraft.returnedTo(
    profile: String?,
    key: String,
    kept: UnsubmittedNativeRecovery,
): Boolean {
    val queue = kept.queue
    if (kept.returnedId == null && !queue.containsReturnId(key)) {
        return matchesPayload(profile, key, kept.draft, kept.files, queue.firstTurn)
    }
    // A queued return cannot borrow the model (or an identical body) from the open editor.
    val id = kept.returnedId ?: key
    if (queue.steering?.prompt?.id == id) return false
    val item = queue.entries.singleOrNull { it.id == id } ?: return false
    return matchesPayload(profile, key, item.text, item.attachments, item.firstTurn)
}

/** Check what was transferred, then compare the full original under the preference writer. */
internal fun WorkspacePersistenceCoordinator.clearTransferredDraft(
    original: PendingDraft?,
    profile: String?,
    key: String,
    body: String,
    files: List<ComposerAttachment>,
    model: FirstTurnModel? = null,
) {
    if (original != null && original.matchesPayload(profile, key, body, files, model)) {
        clearDraft(original.slot, expected = original)
    }
}

/** 终态核对拿到的最终正文怎么并进当前回合（P1-5） */
internal sealed interface FinalOutputAction {
    /** [text] 是还没显示的后半段，追加到当前正文 */
    data class Append(
        val text: String,
    ) : FinalOutputAction

    /** 已经完整显示，无需追加 */
    object None : FinalOutputAction

    /** 服务端正文与已显示内容对不上：明确标“不完整”，不静默丢 */
    object Incomplete : FinalOutputAction
}

/**
 * 去掉所有空白并记录“归一化位置 → 原文下标”的映射（P2-7）。
 *
 * 服务端 output 是 delta 原样拼接（没有分隔符），而本地 streamedText 用 "\n\n" 连接多段正文；
 * 只要回合里出现过工具调用/分段，直接 startsWith 必然失败。比较前两侧都去掉空白，
 * 命中前缀后再按映射把偏移还原回原文，追加的仍是服务端原文（保留它自己的空白）。
 */
private fun normalizeForCompare(s: String): Pair<String, IntArray> {
    val sb = StringBuilder(s.length)
    val indexMap = IntArray(s.length + 1)
    s.forEachIndexed { i, c ->
        if (!c.isWhitespace()) {
            indexMap[sb.length] = i
            sb.append(c)
        }
    }
    indexMap[sb.length] = s.length
    return sb.toString() to indexMap
}

/** 服务端 output 与已流式显示正文的合并判据（纯函数，P2-7） */
internal fun finalOutputAction(
    streamed: String,
    output: String,
): FinalOutputAction {
    if (output.isBlank()) return FinalOutputAction.None
    if (streamed.isBlank()) return FinalOutputAction.Append(output)
    if (output == streamed) return FinalOutputAction.None
    if (output.startsWith(streamed)) return FinalOutputAction.Append(output.substring(streamed.length))
    if (streamed.startsWith(output)) return FinalOutputAction.None
    // 空白归一化后再比一次：多段正文（"\n\n" 拼接）与 delta 原样拼接只差空白（P2-7）
    val (normStreamed, _) = normalizeForCompare(streamed)
    val (normOutput, outMap) = normalizeForCompare(output)
    if (normOutput.isEmpty()) return FinalOutputAction.None
    if (normStreamed.isEmpty()) return FinalOutputAction.Append(output)
    if (normOutput == normStreamed) return FinalOutputAction.None
    if (normOutput.startsWith(normStreamed)) {
        // 偏移映射回原文：切在最后一个已匹配字符之后，保留原有的换行/分段（P2-7）
        val lastMatched = outMap[normStreamed.length - 1]
        val cut = (lastMatched + 1).coerceIn(0, output.length)
        val tail = output.substring(cut)
        return if (tail.isBlank()) FinalOutputAction.None else FinalOutputAction.Append(tail)
    }
    if (normStreamed.startsWith(normOutput)) return FinalOutputAction.None
    return FinalOutputAction.Incomplete
}

// ============================================================================
// Activity：登录、接收分享与配置变更
// ============================================================================

class MainActivity : ComponentActivity() {
    internal var lastInteractionAt = 0L
        private set

    override fun onUserInteraction() {
        lastInteractionAt = SystemClock.elapsedRealtime()
        super.onUserInteraction()
    }

    internal val dashboard by lazy { DashboardSessions.get(this) }
    internal val loginTabs = LoginTabs(this)
    internal val themePreferences by lazy { HermesThemePreferences.create(this) }
    internal val themeLibrary by lazy { ThemeLibrary(themePreferences) }
    internal val localeManager by lazy { AppLocaleManager(this) }
    internal var pendingParityAction by mutableStateOf<InboundDelivery?>(null)
        private set
    internal var pendingQuickReplyReturn by mutableStateOf<QuickReplyReturnRecord?>(null)
        private set
    internal var pendingAgentProgressJump by mutableStateOf<AgentProgressJumpRoute?>(null)
        private set

    internal fun consumeQuickReplyReturn(record: QuickReplyReturnRecord): Boolean {
        if (pendingQuickReplyReturn !== record) return false
        pendingQuickReplyReturn = null
        return true
    }

    internal fun consumeAgentProgressJump(route: AgentProgressJumpRoute): Boolean {
        if (pendingAgentProgressJump !== route) return false
        pendingAgentProgressJump = null
        return true
    }

    internal fun consumeInbound(receipt: InboundDelivery): Boolean {
        if (pendingParityAction !== receipt) return false
        pendingParityAction = null
        return true
    }

    private val unassigned by lazy {
        SharedContentInbox(this, getSharedPreferences(LocalDataMigration.SHARE_INBOX, MODE_PRIVATE), lifecycleScope)
    }

    private inner class Workspace(
        val account: DashboardAccount,
    ) {
        val prefs = account.storage.chatPreferences(this@MainActivity)
        val preferences = BotProfilePreferences(prefs, account.storage.key)
        val drafts = ComposerDraftStore(this@MainActivity, account.storage)
        val state =
            ChatState(drafts).apply {
                logged = true
                val phone = account.api.phone
                val boundDrafts = this.drafts
                if (phone?.identity != null && phone.binding.alive && boundDrafts != null) {
                    prebindPhoneStartupDestination(
                        context = this@MainActivity.applicationContext,
                        storage = account.storage,
                        prefs = prefs,
                        preferences = preferences,
                        drafts = boundDrafts,
                        state = this,
                        liveDirectory = account.api.nativeGateway.knownDirectory,
                    )
                }
            }
        val inbox = SharedContentInbox(this@MainActivity, prefs, state.appScope)
        val avatars = BotAvatarBook(this@MainActivity, account.storage)
    }

    private var workspace: Workspace? = null
    internal var assistDraft by mutableStateOf<PhoneAssistDraft?>(null)
    private var shareDeliveryId: String? = null
    private var shareRecipient: String? = null

    private fun currentWorkspace(): Workspace? {
        val account = dashboard.account
        if (workspace?.account !== account) {
            workspace?.let {
                it.state.lockAccount()
                assistDraft = null
                pendingParityAction = null
                pendingQuickReplyReturn = null
                pendingAgentProgressJump = null
            }
            workspace = account?.let { Workspace(it) }
        }
        return workspace
    }

    internal fun visibleAppearance(): HermesThemePackSpec =
        themePreferences.config.forMode(currentWorkspace()?.preferences?.activeMode == UsageMode.Minimal)

    private fun systemDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PhoneAssistService.initStoppedAutonomousStore(this)
        installSelfAppInputWindowCallback(window)
        if (loginTabs.restore(savedInstanceState)) {
            Toast.makeText(this, "上次授权已中断。如未登录，请重新发起授权。", Toast.LENGTH_LONG).show()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                PendingDownloads(applicationContext).recover()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort startup download recovery.
            }
            ResultReminders.cancelLegacyJob(applicationContext)
        }
        // 窗口底色与系统栏跟主题偏好一致：键盘弹出 / 冷启动 / 转场都不会闪出错误底色
        applyWindowAppearance(
            resolveWindowAppearance(this, visibleAppearance(), systemDark()),
            force = true,
        )
        receiveSharedContent(
            intent = intent,
            restoredId = savedInstanceState?.getString("mo.shareDelivery"),
            restoredRecipient = savedInstanceState?.getString("mo.shareRecipient"),
            restoring = savedInstanceState != null,
        )
        if (dashboard.account == null) {
            ResultReminders.take(intent, null)
            RelayNotifications.consume(intent)
            if (savedInstanceState == null && intent.action == ACTION_OPEN_QUICK_REPLY_SESSION) {
                receiveQuickReplyReturn(intent)
            }
            if (intent.action == ACTION_OPEN_AGENT_PROGRESS) {
                if (savedInstanceState == null) {
                    receiveAgentProgressJump(intent)
                } else {
                    AgentProgressJumpIntent.consume(intent)
                }
            }
        }
        if (savedInstanceState == null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            receiveAssistPage(intent)
            receiveParityIntent(intent)
            if (dashboard.account != null) {
                receiveQuickReplyReturn(intent)
                receiveAgentProgressJump(intent)
            }
        } else if (intent.action == ACTION_OPEN_AGENT_PROGRESS) {
            AgentProgressJumpIntent.consume(intent)
        }
        setContent {
            val current = currentWorkspace()
            val effectiveLocale by localeManager.effectiveLocale.collectAsState()
            val layoutDirection by localeManager.layoutDirection.collectAsState()
            ProvideHermesLocaleLayoutDirection(effectiveLocale = effectiveLocale, layoutDirection = layoutDirection) {
                HermesAppTheme(
                    preferences = themePreferences,
                    minimal = current?.preferences?.activeMode == UsageMode.Minimal,
                    themeLibrary = themeLibrary,
                ) {
                    val appearanceConfig = LocalHermesAppearance.current
                    val systemDark = isSystemInDarkTheme()
                    val scheme = MaterialTheme.colorScheme
                    val dark = appearanceConfig.themeMode.resolveDark(systemDark)
                    val windowAppearance = remember(scheme, dark) { resolveHermesWindowAppearance(scheme, dark) }
                    SideEffect { applyWindowAppearance(windowAppearance) }
                    val introduction = rememberProjectIntroduction(dashboard)
                    if (current == null) {
                        LaunchedEffect(Unit) {
                            WorkspaceWidgets.clear(this@MainActivity)
                            SystemIntegrationShortcuts.clearAccountShortcuts(this@MainActivity)
                            HermesQuickTilePrefs.updateRuntimeStatus(this@MainActivity, signedIn = false, activeRunCount = 0)
                        }
                        if (introduction != null) {
                            ProjectWelcome(
                                sharedCount = unassigned.unassignedCount,
                                onContinue = { local ->
                                    introduction.finish()
                                    if (local) dashboard.showPhone() else dashboard.dismissPhone()
                                },
                                introduction = introduction,
                            )
                        } else {
                            val entry = rememberSaveableStateHolder()
                            val draft = rememberSaveable(saver = PhoneEntryDraft.Saver) { PhoneEntryDraft() }
                            entry.SaveableStateProvider(if (dashboard.phoneSheet) "phone" else "remote") {
                                if (dashboard.phoneSheet) {
                                    PhoneGatewaySheet(dashboard, draft, unassigned)
                                } else {
                                    Login()
                                }
                            }
                        }
                    } else {
                        val approvalScopeKey =
                            "${current.account.storage.key}|" +
                                "${current.account.api.nativeGateway.authenticationGeneration}|" +
                                "${current.state.authGeneration}"
                        val approvalJobSelections = rememberRetainedApprovalJobSelectionStore(approvalScopeKey)
                        CompositionLocalProvider(LocalApprovalJobSelectionStore provides approvalJobSelections) {
                            key(current) { AccountContent(current) }
                        }
                        PhonePermissions.Present(
                            current.account.storage.identity,
                            if (current.account.api.phone != null) "本机" else current.account.api.origin.host,
                        )
                        if (dashboard.phoneSheet) PhoneGatewaySheet(dashboard)
                    }
                    // An import started before login can finish after the account opens.
                    unassigned.loginNotice(current?.inbox)?.let { issue ->
                        ShareNoticeDialog(issue.message) { unassigned.dismissIncomingNotice(issue) }
                    }
                }
            }
        }
    }

    @Composable
    internal fun Login(dashboard: DashboardSessions = this.dashboard) {
        val offer = dashboard.legacyOffer
        if (offer != null) {
            LegacyDataClaimScreen(dashboard, offer)
            return
        }
        NousLoginScreen(
            sharedCount = unassigned.unassignedCount,
            initialError = dashboard.error,
            activeServer = dashboard.selected,
            onDevice = dashboard::showPhone,
            questions = unassigned,
            confirmPrivateServer = dashboard::confirmPrivateServer,
            servers = dashboard.servers,
            onSelectServer = dashboard::select,
            onRemoveServer = dashboard::remove,
            signIn = { server -> dashboard.signIn(server, loginTabs) },
            onCancel = dashboard::cancelLogin,
            onSignedIn = dashboard::completeLogin,
            discoverProviders = dashboard::fetchAuthProviders,
            lastProvider = dashboard::lastProvider,
            signInWithPassword = { server, provider, username, password ->
                dashboard.signInWithPassword(server, provider, username, password)
            },
        )
    }

    @Composable
    private fun AccountContent(current: Workspace) {
        val account = current.account
        val storage = account.storage
        LaunchedEffect(account.storage.key) {
            if (dashboard.account === account) {
                applyPendingFirstLaunchNotificationOptIn(this@MainActivity, account)
            }
        }
        LaunchedEffect(unassigned.batches) {
            if (dashboard.account === account) current.inbox.acceptUnassigned(unassigned, storage.identity)
        }
        CompositionLocalProvider(
            LocalPreviewBook provides remember(storage.key) { PreviewBook(storage.key) },
            LocalPhotoPositions provides current.state.photoPositions,
            LocalAvatarBook provides current.avatars,
            LocalPhoneApi provides account.api.takeIf { it.phone != null },
        ) {
            Root(
                this,
                account.api,
                current.state,
                current.inbox,
                storage.searchDatabaseName,
                current.prefs,
                storage.key,
                onSignOut = {
                    PhoneAssistService.clearStoppedAutonomousGrants(account.storage.identity)
                    dashboard.signOut(account.api, it)
                },
                onSwitchServer = dashboard::chooseAnother,
                dashboardAccount = account,
                accountPreferences = current.preferences,
                onClaimLegacy =
                    if (remember(storage) { dashboard.migration.canClaimLegacy(storage) }) {
                        { dashboard.requestClaim(account) }
                    } else {
                        null
                    },
            )
        }
    }

    @Deprecated("Login tabs require the platform request code to close only the current authorization surface")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        loginTabs.returned(requestCode)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A task-only return contains no authorization data. Preserve any pending share and its delivery ID.
        if (intent.action == LOGIN_TAB_RETURN) return
        setIntent(intent)
        receiveSharedContent(intent, null, null, restoring = false)
        if (dashboard.account == null) {
            ResultReminders.take(intent, null)
            RelayNotifications.consume(intent)
        }
        receiveAssistPage(intent)
        receiveParityIntent(intent)
        receiveQuickReplyReturn(intent)
        receiveAgentProgressJump(intent)
    }

    private fun receiveAgentProgressJump(intent: Intent?) {
        val route = AgentProgressJumpIntent.consume(intent) ?: return
        val active = currentWorkspace()
        val matchesActiveAccount =
            active != null &&
                active.state.logged &&
                active.account.storage.key == route.accountId &&
                normalizeProgressOrigin(
                    active.account.api.origin
                        .toString(),
                ) == route.serverOrigin
        if (matchesActiveAccount) {
            pendingAgentProgressJump = route
        } else {
            val message = AgentProgressCopy.staleJumpNoAccount(localeManager.effectiveLocale.value)
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun receiveQuickReplyReturn(intent: Intent?) {
        val record = QuickReplyReturnStore.consume(this, intent) ?: return
        val active = currentWorkspace()
        val hashMatch =
            active != null &&
                active.state.logged &&
                externalHandoffAccountHash(active.account.storage.identity) == record.accountKeyHash &&
                active.account.api.origin
                    .toString()
                    .trimEnd('/') == record.origin.trimEnd('/')
        if (hashMatch) {
            pendingQuickReplyReturn = record
        } else {
            Toast.makeText(this, "请连接原账号后打开原会话核对草稿。", Toast.LENGTH_LONG).show()
        }
    }

    private fun receiveParityIntent(intent: Intent?) {
        pendingParityAction = null
        val active = currentWorkspace()
        val expectedHash =
            active
                ?.account
                ?.storage
                ?.identity
                ?.takeIf(String::isNotBlank)
                ?.let(::externalHandoffAccountHash)
        val action = runCatching { extractParityInboundAction(intent, expectedHash) }.getOrNull()
        if (action != null && active != null && active.state.logged) {
            pendingParityAction = InboundDelivery(action, active.account, active.state)
        } else if (action != null ||
            intent?.action == HERMES_ACTION_EXTERNAL_HANDOFF ||
            intent?.action == ACTION_HERMES_LAUNCHER_SHORTCUT
        ) {
            Toast.makeText(this, "请连接原账号后重新打开。", Toast.LENGTH_LONG).show()
        }
    }

    private fun receiveAssistPage(intent: Intent?) {
        val page = PhoneAssist.takeDraft(intent) ?: return
        if (dashboard.account != null && PhoneAssist.policy(this).canRead) {
            assistDraft = page
        } else {
            android.widget.Toast
                .makeText(
                    this,
                    "登录 ${getString(R.string.app_name)} 后可加入私聊草稿",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
        }
    }

    private fun receiveSharedContent(
        intent: Intent?,
        restoredId: String?,
        restoredRecipient: String?,
        restoring: Boolean = restoredId != null,
    ) {
        val current = currentWorkspace()
        val recipient = current?.account?.storage?.identity ?: LocalDataMigration.SHARE_INBOX
        val decision =
            resolveSharedIntentDelivery(
                isSendAction =
                    intent != null &&
                        (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE),
                launchedFromHistory =
                    intent != null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0,
                restoring = restoring,
                restoredId = restoredId,
                restoredRecipient = restoredRecipient,
                currentRecipient = recipient,
                newDeliveryId = { Api.newIdempotencyKey() },
            )
        shareDeliveryId = decision.nextState.deliveryId
        shareRecipient = decision.nextState.recipient
        val id = decision.ingestDeliveryId ?: return
        if (intent != null) (current?.inbox ?: unassigned).receive(intent, id)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        loginTabs.save(outState)
        shareDeliveryId?.let { outState.putString("mo.shareDelivery", it) }
        outState.putString("mo.shareRecipient", shareRecipient)
    }

    /**
     * configChanges 声明后 Activity 不重建，这里手动重设窗口底色与系统栏样式，
     * 保证切深浅色/旋转时背景与状态栏不残留旧主题色（§5.5）。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val dark =
            (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        applyWindowAppearance(
            resolveWindowAppearance(this, visibleAppearance(), dark),
            force = true,
        )
    }

    private var lastAppliedWindowAppearance: HermesWindowAppearance? = null

    private fun applyWindowAppearance(
        appearance: HermesWindowAppearance,
        force: Boolean = false,
    ) {
        val previous = lastAppliedWindowAppearance
        if (!force && previous == appearance) return
        lastAppliedWindowAppearance = appearance
        if (previous == null) {
            // Register edge-to-edge once. AndroidX can re-evaluate these on a configuration
            // dispatch, so the detectors must use the live appearance, not the launch theme.
            enableEdgeToEdge(
                statusBarStyle =
                    SystemBarStyle.auto(appearance.statusBarArgb, appearance.statusBarArgb) {
                        lastAppliedWindowAppearance?.lightStatusBars == false
                    },
                navigationBarStyle =
                    SystemBarStyle.auto(appearance.navigationBarArgb, appearance.navigationBarArgb) {
                        lastAppliedWindowAppearance?.lightNavigationBars == false
                    },
            )
        }
        window.setBackgroundDrawable(ColorDrawable(appearance.backgroundArgb))
        syncSystemBarIcons()
        // The decor can apply its theme after Activity.onConfigurationChanged or focus.
        // Read the latest value at the next frame, even if Compose already recomposed.
        if (force) window.decorView.postOnAnimation { syncSystemBarIcons() }
    }

    private fun syncSystemBarIcons() {
        if (isDestroyed || isFinishing) return
        val current = lastAppliedWindowAppearance ?: return
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = current.lightStatusBars
            isAppearanceLightNavigationBars = current.lightNavigationBars
        }
    }

    private val updateChecks by lazy {
        ForegroundUpdateChecks(lifecycleScope) { AndroidUpdates.get(this)?.foreground() }
    }

    override fun onResume() {
        super.onResume()
        MobileConnectorBackgroundRegistry.onUserEnteredForeground()
        localeManager.syncFromSystem()
        if (AndroidUpdates.get(this) != null) updateChecks.resume()
    }

    override fun onPause() {
        updateChecks.pause()
        super.onPause()
    }

    private var networkWake: Job? = null

    override fun onStart() {
        super.onStart()
        NativeReconnectWake.fire()
        networkWake = lifecycleScope.launch { DeviceNetwork.foreground(applicationContext) }
    }

    override fun onStop() {
        networkWake?.cancel()
        networkWake = null
        super.onStop()
    }

    override fun onDestroy() {
        // Activity 级作用域（加载更多等善后动作）随 Activity 一起收尾
        workspace?.state?.dispose()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            // 键盘/对话框/切回前台后系统可能重置状态栏颜色与图标明暗，重新套一次
            applyWindowAppearance(resolveWindowAppearance(this, visibleAppearance(), systemDark()), force = true)
        }
    }
}

// ============================================================================
// 根：登录页 / 聊天页 + 多会话事件流接线
// ============================================================================

private data class TurnOwnerKey(
    val state: ChatState,
    val api: Api,
    val accountKey: String,
    val logged: Boolean,
    val authGeneration: Int,
    val gatewayAuthGeneration: Long,
    val dashboardAccount: DashboardAccount?,
)

@Composable
internal fun Root(
    activity: MainActivity,
    api: Api,
    state: ChatState,
    sharedContent: SharedContentInbox?,
    searchDatabaseName: String,
    prefs: SharedPreferences,
    accountKey: String,
    onSignOut: (String?) -> Unit,
    onSwitchServer: () -> Unit,
    onClaimLegacy: (() -> Unit)? = null,
    dashboardAccount: DashboardAccount? = null,
    initialPage: HomePage? = null,
    accountPreferences: BotProfilePreferences? = null,
    recorder: VoiceAudioRecorderBackend? = null,
) {
    if (!state.logged) {
        activity.Login()
        return
    }
    ObservePromptDeadlines(state)
    val p = LocalPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val displaySettings = rememberTranscriptDisplay(prefs)
    val botPreferences = accountPreferences ?: remember(prefs, api, accountKey) { BotProfilePreferences(prefs, accountKey) }
    val usageMode = botPreferences.activeMode
    val minimal = usageMode == UsageMode.Minimal
    val compactChat = !minimal && compactChatWindow()
    val scheduleNavigation = remember(accountKey, state.authGeneration) { ScheduleNavigation() }
    val scheduledDrafts = remember(accountKey) { ScheduledDraftStore(ctx.accountPreferences("scheduledDrafts", accountKey)) }
    val approvalJobSelections =
        LocalApprovalJobSelectionStore.current
            ?: remember(accountKey, state.authGeneration) { ApprovalJobSelectionStore() }
    val navigation =
        rememberMobileNavigation(
            accountKey,
            initialPage,
            state.authGeneration,
            botPreferences.lastMessageTabIsGroups(),
        )
    val homeState = key(accountKey) { rememberSaveableStateHolder() }
    val markers = remember(prefs, accountKey) { MessageReadState(prefs, accountKey) }
    val groupPresets = remember(prefs, accountKey) { GroupPresets(prefs, accountKey) }
    var pendingManageRoom by remember(accountKey) { mutableStateOf<String?>(null) }
    var nextProfile by remember(botPreferences) { mutableStateOf(botPreferences.selected()) }
    val parity = rememberParityRootState(ctx, api, accountKey, navigation)
    val inputHistories =
        remember(api, accountKey, state.authGeneration) {
            ComposerHistoryBook(ctx.applicationContext, accountKey, api)
        }
    val templates =
        remember(api, accountKey, state.authGeneration, api.nativeGateway.authenticationGeneration) {
            TaskTemplateStore(ctx.applicationContext, accountKey)
        }
    val localSearch = remember(ctx, searchDatabaseName, state.logged, state.authGeneration) { LocalSessionSearch(ctx, searchDatabaseName) }
    val revokedHistoryRef = remember(api, state.logged, state.authGeneration) { arrayOfNulls<SessionHistoryLoader>(1) }
    val profiles =
        remember(
            api,
            state.logged,
            state.authGeneration,
            api.nativeGateway.authenticationGeneration,
            inputHistories,
            templates,
            localSearch,
        ) {
            BotProfileStore(ctx.applicationContext, accountKey, api.nativeGateway, botPreferences) { allowed ->
                state.holdUnauthorizedQueues(allowed)
                localSearch.revokeProfilesSynchronously(state.appScope, allowed)
                revokedHistoryRef[0]?.let { loader ->
                    val revokedKeys =
                        state.sessions.values
                            .filter { it.botProfile?.let { p -> p !in allowed } == true }
                            .flatMap { it.knownSessionKeys() }
                            .toSet()
                    if (revokedKeys.isNotEmpty()) loader.invalidateSessionReads(revokedKeys)
                    loader.transcripts.evictWhere { it.sessionProfile()?.let { p -> p !in allowed } == true }
                }
                inputHistories.retain(allowed)
                groupPresets.retainProfiles(allowed)
                templates.retainProfiles(allowed)
            }.also {
                it.onProfileDenied = templates::retireProfile
                val phone = api.phone
                if (phone?.identity != null && phone.binding.alive) {
                    it.adoptVerifiedDirectory(api.nativeGateway, api.nativeGateway.authenticationGeneration)
                }
            }
        }
    val botCreator = remember(profiles) { DashboardBotCreator(api) }
    val chatContracts = remember(profiles) { mutableStateMapOf<String, NativeChatContract>() }
    val botDirectory = profiles.directory
    val workspaces = remember(profiles) { WorkspaceReadStores(ctx.applicationContext, accountKey) }
    val resultInbox = remember(api) { ResultInboxStore.get(ctx, accountKey) }
    val groups = remember(profiles) { HostedGroups(ctx.applicationContext, accountKey, api.nativeGateway::withProfile) }
    val groupPeers =
        remember(groups, activity.dashboard.credentialRevision) {
            val auth = state.authGeneration
            GroupPeerCoordinator(activity.dashboard, api, groups, profiles, current = {
                state.logged && state.authGeneration == auth
            })
        }
    val workgroupStore = remember(profiles) { WorkgroupDraftStore(ctx.applicationContext, accountKey) }
    val readingPositions = remember(api) { ChatReadingPositionStore(ctx.accountPreferences("readingPositions", accountKey), accountKey) }

    fun canDisplayProfile(name: String?): Boolean =
        canDisplayBotProfile(name, profiles.directory, profiles.directoryVerified, profiles.directoryDenied)

    val archivedEntriesRef = remember(api, state.authGeneration) { arrayOfNulls<() -> Collection<DirectorySession>>(1) }

    fun currentArchivedEntries(): Collection<DirectorySession> = archivedEntriesRef[0]?.invoke().orEmpty()

    fun currentForkChildKeys(links: Collection<SessionForkLink> = state.knownForkLinks): Set<String> =
        sessionForkChildKeys(
            state.directory.sessions().asSequence() + currentArchivedEntries().asSequence(),
            links,
        )

    fun currentForkParentMap(links: Collection<SessionForkLink> = state.knownForkLinks): Map<String, Set<String>> =
        sessionForkParentMap(
            state.directory.sessions().asSequence() + currentArchivedEntries().asSequence(),
            links,
        )

    fun crossesForkBoundary(s: SessionState): Boolean = s.crossesForkBoundary(state, ::currentArchivedEntries)

    fun sessionAliases(
        profile: String,
        id: String?,
    ): Set<String> {
        val index = SessionIdentityIndex.from(state.directory, currentArchivedEntries(), state.knownForkLinks)
        val entry = index.findDirectoryEntry(profile, id) ?: return emptySet()
        if (index.isFork(entry)) {
            return listOf(entry.sessionId, entry.storedSessionId)
                .filter(String::isNotBlank)
                .mapTo(mutableSetOf()) { it.rawSessionId() }
        }
        return (entry.aliases - index.forkChildKeys)
            .filter(String::isNotBlank)
            .mapTo(mutableSetOf()) { it.rawSessionId() }
    }

    val sprint =
        remember(api, accountKey, chatContracts, profiles, state.logged, state.authGeneration) {
            SprintWorkspaceController(
                context = ctx.applicationContext,
                api = api,
                accountKey = accountKey,
                scope = scope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = ::canDisplayProfile,
                sessionAliases = ::sessionAliases,
                chatDraftPrefs = prefs,
                modelProfilePreferences = botPreferences,
                modelProfiles = profiles,
                revokeDiscoveries = { profile, sid -> parity.artifactTracker.revoke(api.origin.toString(), profile, sid) },
                onContractObserved = { profile, contract -> chatContracts[profile] = contract },
            )
        }

    archivedEntriesRef[0] = { sprint.archivedEntries.values.flatten() }
    val organization =
        remember(api, accountKey, state, sprint) {
            SessionOrganization(ctx.accountPreferences("shelves", accountKey)) { currentForkChildKeys() }
        }
    val personalAccess =
        remember(api, accountKey, organization, templates) {
            PersonalSessionAccess(
                ctx.accountPreferences("personalAccess", accountKey),
                savedSessions = { readSavedSessionIndex(prefs).entries },
            ) { personalSessionSources(organization, templates, recoverAliases = true, parents = currentForkParentMap()) }
        }
    val archives = remember(organization, state.authGeneration) { ArchiveChanges() }

    fun canListSessions(name: String?): Boolean = canDisplayProfile(name) && !sprint.isDirectoryDenied(name)

    val wave2 =
        remember(api, sprint, accountKey, state.logged, state.authGeneration, recorder) {
            Wave2WorkspaceController(
                context = ctx.applicationContext,
                api = api,
                sprint = sprint,
                accountKey = accountKey,
                scope = scope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = ::canDisplayProfile,
                directoryGrant = profiles::avatarGrant,
                recorder = recorder,
                onToast = { shortMsg ->
                    Toast.makeText(ctx, shortMsg, Toast.LENGTH_SHORT).show()
                },
            )
        }
    val taskAccess =
        remember(api, state, profiles, sprint, personalAccess, state.authGeneration, api.nativeGateway.authenticationGeneration) {
            TaskAccess(api, state, profiles, sprint, personalAccess)
        }
    val agentDistributionClient =
        remember(api, accountKey, state.logged, state.authGeneration, api.nativeGateway.authenticationGeneration) {
            runCatching { api.nativeGateway.agentDistributionClient() }.getOrNull()
        }
    val botProfileClient =
        remember(api, accountKey) {
            BotProfileClient(api.nativeGateway)
        }
    val subagentControlClient =
        remember(api, accountKey, profiles, sprint, taskAccess, state.authGeneration) {
            val auth = state.authGeneration
            val gatewayGeneration = api.nativeGateway.authenticationGeneration
            SubagentControlClient { prof, method, params, verifySelection ->
                val sid = params.getString("session_id")
                val route = taskAccess.routeEpoch
                val grant = profiles.profileGrant(prof)
                val retained = sprint.captureSessionRecheck(prof, setOf(sid))
                val owner =
                    state.sessions.values.singleOrNull {
                        it.botProfile == prof && resolveSubagentControlSessionId(it) == sid
                    } ?: throw NativeTurnUnconfirmed()
                val revision = owner.accessRevision
                val turn = owner.live
                val epoch = sprint.captureSessionEpoch(owner.key)

                fun checkTarget() {
                    verifySelection()
                    if (taskAccess.routeEpoch != route ||
                        !api.services.canAttemptTask(prof, sid, method) ||
                        !state.logged ||
                        state.authGeneration != auth ||
                        state.sessions[owner.key] !== owner ||
                        api.nativeGateway.authenticationGeneration != gatewayGeneration ||
                        owner.accessRevision != revision ||
                        owner.live !== turn ||
                        owner.stale ||
                        owner.directoryViewOnly ||
                        owner.botProfile != prof ||
                        resolveSubagentControlSessionId(owner) != sid ||
                        !retained() ||
                        taskAccess.sessionHidden(prof, sid) ||
                        !sprint.isSessionEpochCurrent(owner.key, epoch) ||
                        !profiles.canReceiveChat(prof, grant) ||
                        !profiles.canStartChat(prof)
                    ) {
                        throw NativeTurnUnconfirmed()
                    }
                }
                checkTarget()
                api.nativeGateway.callParityTool(prof, method, params, ::checkTarget).also { checkTarget() }
            }
        }
    var paletteCatalog by remember(navigation) { mutableStateOf<InboxProjects?>(null) }
    var requestedProject by remember(navigation) { mutableStateOf<DirectedProject?>(null) }
    val searchState =
        rememberRootSearchNavigationState(
            state = state,
            navigation = navigation,
            localSearch = localSearch,
        )
    var paletteConversation by remember(navigation) { mutableStateOf<SessionState?>(null) }
    val accountLibrary =
        remember(wave2, groups) {
            val generation = state.authGeneration
            AccountLibrary(
                wave2,
                groups,
                { state.logged && state.authGeneration == generation },
                ::canDisplayProfile,
                { profile, id -> sprint.isDirectoryDenied(profile) || taskAccess.sessionHidden(profile, id) },
                ::sessionAliases,
                api.sentPhotos(),
            )
        }
    DisposableEffect(accountLibrary, groups, templates) {
        groups.onForgetRoom = { room ->
            templates.retireRoom(room.profile, room.key)
            accountLibrary.forgetRoom(room)
        }
        onDispose { groups.onForgetRoom = null }
    }
    LaunchedEffect(accountLibrary) { accountLibrary.collectGroupResults() }
    val multiSelectDeleteMode = navigation.settingsOrigin?.selecting == true
    ListeningSession(accountKey, state.logged, profiles, groups, workspaces)
    val groupWorkgroup =
        rememberGroupAndWorkgroupState(
            profiles = profiles,
            taskAccess = taskAccess,
            authGeneration = state.authGeneration,
        )
    var selectedBotFilter by remember(state.authGeneration) { mutableStateOf<String?>(null) }
    var includeExternalChannels by remember(state.authGeneration) { mutableStateOf(false) }
    val connectionState = rememberRootConnectionStatusState(api, state, workspaces)
    val capabilityReads = remember(api, state.logged, state.authGeneration) { CapabilityReads(scope) }
    val capabilitySnapshots = capabilityReads.values
    val primaryBot = botDirectory?.defaultProfile

    fun stableReadingSessionId(s: SessionState): String? {
        if (s.hostedRoomKey != null || s.stale || s.placeholderSid || crossesForkBoundary(s)) return null
        return (s.storedSessionId ?: s.sessionId)?.takeIf { it.isNotBlank() }
    }

    fun nextRoute(): String? = nextProfile ?: profiles.directory?.defaultProfile

    fun canChat(profile: String?): Boolean = profiles.canStartChat(profile)

    fun roomSlot(s: SessionState): String? = s.hostedRoomKey ?: if (s === state.composer) s.composerSlot else null

    fun isSessionDenied(s: SessionState): Boolean =
        isRootSessionDenied(
            session = s,
            awaitingDirectoryCheck = profiles.awaitingDirectoryCheck,
            awaitingRecovery = personalAccess::awaitingRecovery,
            isPhysicalHidden = taskAccess::sessionHidden,
        )

    fun canEditTarget(s: SessionState): Boolean {
        if (s.directoryViewOnly ||
            s.forkQuarantined ||
            isSessionDenied(s) ||
            !canDisplayProfile(s.botProfile) ||
            crossesForkBoundary(s)
        ) {
            return false
        }
        val room = roomSlot(s)?.let(groups::roomForDraft) ?: return s.hostedRoomKey == null
        return room.members.isNotEmpty() && canDisplayProfile(room.profile) && groups.canReadRoom(room)
    }

    fun inputHistoryGrant(target: SessionState): Long? {
        val profile = target.botProfile ?: return null
        if (botPreferences.activeMode == UsageMode.Minimal ||
            state.current !== target ||
            !canEditTarget(target) ||
            target.stale ||
            target.hostedRoomKey != null ||
            roomSlot(target)?.let(groups::roomForDraft) != null
        ) {
            return null
        }
        val grant = profiles.avatarGrant(profile) ?: return null
        return grant.takeIf { profiles.canReceiveChat(profile, it) }
    }

    fun inputHistoryFor(target: SessionState): ComposerHistory? {
        val profile = target.botProfile ?: return null
        val grant = inputHistoryGrant(target) ?: return null
        val auth = state.authGeneration
        return inputHistories.forProfile(
            profile,
            grant,
            allowed = {
                state.logged &&
                    state.authGeneration == auth &&
                    profiles.canReceiveChat(profile, grant) &&
                    botPreferences.activeMode != UsageMode.Minimal
            },
            online = { profiles.canStartChat(profile) },
        )
    }

    fun hydrateReadingPosition(
        s: SessionState,
        touch: Boolean = true,
    ) {
        if (!state.logged || s.readingPosition != null || s.hostedRoomKey != null || s.stale || s.placeholderSid) return
        if (!canDisplayProfile(s.botProfile) || crossesForkBoundary(s)) return
        val restored =
            if (touch) {
                readingPositions.readAny(s.botProfile, s.storedSessionId, s.sessionId)
            } else {
                readingPositions.peekAny(s.botProfile, s.storedSessionId, s.sessionId)
            }
        if (restored != null) s.readingPosition = restored
    }

    fun touchReadingPosition(s: SessionState) {
        if (!state.logged || s.readingPosition == null || s.hostedRoomKey != null || s.stale || s.placeholderSid) return
        if (!canDisplayProfile(s.botProfile) || crossesForkBoundary(s)) return
        readingPositions.readAny(s.botProfile, s.storedSessionId, s.sessionId)
    }

    fun saveReadingPositionNow(s: SessionState) {
        if (!state.logged || !canDisplayProfile(s.botProfile)) return
        val sid = stableReadingSessionId(s) ?: return
        if (s.readingPosition == null && s.readingPositionRevision == 0) return
        readingPositions.save(s.botProfile, sid, s.readingPosition)
    }
    val network = rememberDeviceNetwork(ctx, activity.lifecycle)
    val instanceUsesRoute = api.services.instancePath != ServicePath.LOOPBACK
    val networkOnline = !instanceUsesRoute || !network.disconnected
    val networkRestricted = instanceUsesRoute && network.accessIssue == ServiceIssue.APP_RESTRICTED
    val networkRevision = if (state.logged) network.revision else 0
    val chatConnections by api.nativeGateway.activeChatConnections.collectAsState()

    fun branchPrefs(profile: String?) =
        if (profile ==
            null
        ) {
            prefs
        } else {
            ctx.getSharedPreferences("mo.branches.$accountKey.$profile".replace('/', '_'), Context.MODE_PRIVATE)
        }
    val routes = botDirectory?.profiles.orEmpty()
    val verifiedRoutes = if (profiles.directoryVerified) routes else emptyList()
    val forkLinks =
        buildList {
            if (state.logged) {
                for (profile in routes) {
                    key(profile) {
                        val current = state.current.sessionId.takeIf { state.current.botProfile == profile }
                        addAll(rememberSessionForkLinks(branchPrefs(profile), current).map { it.forProfile(profile) })
                    }
                }
            }
        }
    SideEffect { state.knownForkLinks = forkLinks }
    var workspace by navigation::workspace
    val settingsHomeScroll = key(accountKey, state.authGeneration) { rememberScrollState() }
    val drawer = key(state, state.logged, state.authGeneration) { rememberDrawerState(DrawerValue.Closed) }

    fun leaveSelection() {
        if (navigation.settingsOrigin?.selecting != true) return
        val returnTo = navigation.returnToSettings()
        if (workspace == null) workspace = returnTo
        scope.launch { drawer.snapTo(DrawerValue.Closed) }
    }

    LaunchedEffect(multiSelectDeleteMode, drawer) {
        if (multiSelectDeleteMode && !drawer.isOpen) drawer.open()
    }

    fun revealDestinationChat() {
        paletteConversation = null
        if (workspace is HermesWorkspace.SidebarPage) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
        }
        navigation.showLinkedConversation()
    }

    val inboxState =
        rememberRootResultAndInboxState(
            state = state,
            resultInbox = resultInbox,
            groups = groups,
            minimal = minimal,
        )
    BindResultNotificationIntents(
        activity = activity,
        accountKey = accountKey,
        state = state,
        resultInbox = resultInbox,
        groups = groups,
        inboxState = inboxState,
    )
    LaunchedEffect(state.currentKey) {
        searchState.clearCachedLocationIfOtherSession(state.currentKey)
    }
    val attachmentStore = remember(ctx.applicationContext) { ComposerAttachmentStore(ctx.applicationContext) }
    val attachmentIntake =
        rememberComposerAttachmentIntake(
            state,
            attachmentStore,
            ::canEditTarget,
            roomScope = { target -> roomSlot(target)?.let(groups::attachmentScope) },
            profileAccess = { it.botProfile?.let(api.nativeGateway::phoneProfileAccess) },
        ) { owner, files ->
            canEditTarget(owner) && owner.addDraftAttachments(files, attachmentStore::hasFile)
        }
    LaunchedEffect(attachmentStore, api, accountKey) {
        withContext(Dispatchers.IO) {
            try {
                api.sentPhotos()?.prune()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort startup download recovery.
            }
            synchronized(SharedContentInbox.transferLock) {
                val retained =
                    try {
                        LocalDataMigration(ctx).retainedAttachmentIds() +
                            retainedComposerAttachmentIds(prefs.all) +
                            retainedPendingCameraCaptureAttachmentIds(prefs.all) +
                            groups.attachmentIds() +
                            workgroupStore.attachmentIds()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                if (retained != null) attachmentStore.prune(retained)
            }
        }
    }

    // ------------------------------------------------------------ 持久化

    val latestSaveReadingPosition by rememberUpdatedState(::saveReadingPositionNow)
    val persistence =
        remember(prefs, state, accountKey) {
            WorkspacePersistenceCoordinator(
                prefs = prefs,
                accountKey = accountKey,
                isLogged = { state.logged },
                isRestored = { state.restored },
                currentSession = { state.current },
                composerSession = { state.composer },
                sessionOrder = { state.order },
                sessions = { state.sessions },
                saveReadingPosition = { latestSaveReadingPosition(it) },
                returningCheckpoints = state.returnedDrafts::returningCheckpoints,
                commitReturnedDraftsIfWaiting = { writeIndex ->
                    if (state.returnedDrafts.waiting) {
                        state.returnedDrafts.commit(prefs, state.drafts, writeIndex)
                    } else {
                        null
                    }
                },
            )
        }

    // ------------------------------------------------------------ 基础动作

    fun lockWorkspace() {
        if (!state.logged) return
        saveReadingPositionNow(state.current)
        state.lockAccount()
        wave2.clearForAccountBoundary(ctx.cacheDir)
        sprint.clearAll()
        profiles.close()
        groups.close()
        inboxState.clearRequestedResult()
        activity.assistDraft = null
    }

    val lockCurrentWorkspace by rememberUpdatedState(::lockWorkspace)
    DisposableEffect(dashboardAccount) {
        val detach = dashboardAccount?.attachView { lockCurrentWorkspace() }
        onDispose { detach?.invoke() }
    }
    DisposableEffect(wave2, activity) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP ||
                    event == Lifecycle.Event.ON_PAUSE &&
                    (wave2.voiceState is VoiceDictationState.Recording || wave2.voiceState is VoiceDictationState.Transcribing)
                ) {
                    wave2.resetVoiceForSessionSwitch()
                }
            }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            wave2.clearForAccountBoundary(ctx.cacheDir)
        }
    }

    fun leaveWorkspace(then: () -> Unit) {
        if (!state.logged) return
        lockWorkspace()
        then()
    }

    val savedLogins =
        rememberServerLogins(
            activity.dashboard,
            api.origin.toString(),
            state.authGeneration,
            visible = workspace is HermesWorkspace.Settings || groupWorkgroup.showGroupManage,
        )
    val accountSwitch =
        rememberRootAccountSwitchCoordinator(
            dashboard = activity.dashboard,
            api = api,
            state = state,
            scope = scope,
            phoneOrigin = phoneOrigin,
            openServerLogin = { originKey ->
                workspace =
                    HermesWorkspace.Settings(
                        nextProfile ?: primaryBot,
                        initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
                        serverToLogin = originKey,
                    )
            },
            onFailureHint = { failure -> state.hint = failure },
        )

    fun endSession(
        genAtRequest: Int,
        message: String?,
    ) {
        if (shouldHandle401(genAtRequest, state.authGeneration, state.logged)) leaveWorkspace { onSignOut(message) }
    }

    fun handle401(genAtRequest: Int = state.authGeneration) {
        endSession(genAtRequest, LOGIN_EXPIRED_MESSAGE)
    }

    fun creationModels(owner: String): BotCreationCatalog {
        val auth = state.authGeneration
        return BotCreationCatalog(
            snapshot = sprint.modelCatalogFor(owner),
            loading = sprint.modelCatalogLoading[owner] == true,
            failed = sprint.modelCatalogErrors[owner] != null,
            watch = sprint.modelCatalogWatch(owner, auth, wave2.hermesFeatures(api), ::handle401),
        ) {
            if (state.logged && state.authGeneration == auth && profiles.directoryVerified && profiles.directory?.defaultProfile == owner) {
                sprint.loadModelCatalog(owner, auth, force = true, onUnauthorized = ::handle401)
            }
        }
    }

    LaunchedEffect(wave2, state.logged, state.authGeneration) {
        if (!state.logged) return@LaunchedEffect
        val gen = state.authGeneration
        ListeningVoiceSettings.switchAccount(ctx, accountKey)
        wave2.configureListeningServerTts(gen, ::handle401)
    }

    val evictionCoordinator =
        rememberSessionEvictionCoordinator(
            state = state,
            api = api,
            profiles = profiles,
            accountKey = accountKey,
            sprint = sprint,
            wave2 = wave2,
            persistence = persistence,
            stores =
                RootSessionEvictionStores(
                    archives = archives,
                    personalAccess = personalAccess,
                    organization = organization,
                    templates = templates,
                    workgroupStore = workgroupStore,
                    workspaces = workspaces,
                    resultInbox = resultInbox,
                    readingPositions = readingPositions,
                    artifactTracker = parity.artifactTracker,
                ),
            onClearSearchMatches = searchState::clearSearchMatchesForKeys,
        )
    val directoryBinding =
        rememberSessionDirectoryObservationOwner(
            state = state,
            api = api,
            profiles = profiles,
            accountKey = accountKey,
            sprint = sprint,
            taskAccess = taskAccess,
            wave2 = wave2,
            persistence = persistence,
            localSearch = localSearch,
            capabilityReads = capabilityReads,
            chatContracts = chatContracts,
            eviction = evictionCoordinator,
            revokedHistoryRef = revokedHistoryRef,
            environment =
                RootDirectoryEnvironment(
                    servers = activity.dashboard.servers,
                    networkRevision = networkRevision,
                    includeExternalChannels = includeExternalChannels,
                    verifiedRoutes = verifiedRoutes,
                    forkLinks = forkLinks,
                ),
            onUnauthorized = ::handle401,
        )
    val directoryOwner = directoryBinding.owner
    val directoryHandles = directoryBinding.handles
    val activeProfiles = directoryHandles.activeProfiles
    val directoryRouter = directoryHandles.directoryRouter
    val conversationReads =
        rememberRootConversationReads(
            api = api,
            state = state,
            profiles = profiles,
            groups = groups,
            sprint = sprint,
            markers = markers,
            directoryRouter = directoryRouter,
            resultInbox = resultInbox,
            onMarked = { parity.onboardingStore.mastered(GuidanceCue.Unread) },
        )
    val artifactReconciler = directoryHandles.artifactReconciler
    val observationCoordinator = directoryHandles.observationCoordinator
    val historyLoader = directoryHandles.historyLoader
    val directoryPolling = directoryBinding.directoryPolling
    val referenceAccess = directoryHandles.referenceAccess
    val transcripts = historyLoader.transcripts
    val foregroundReplies = directoryHandles.foregroundReplies

    fun refreshCapabilities(
        targetProfile: String?,
        includeDetails: Boolean,
        manual: Boolean = false,
        skillsChanged: Boolean = false,
        includeMemory: Boolean = true,
    ) = directoryOwner.refreshCapabilities(targetProfile, includeDetails, manual, skillsChanged, includeMemory)

    fun observedActivity(profile: String?) = directoryOwner.observedActivity(profile)

    fun canObserve(session: SessionState) = directoryOwner.canObserve(session)

    fun reconcileObservedActivity(
        observed: SessionObservationCoordinator.ObservationActivity,
        fullDirectory: SessionObservationCoordinator.DirectoryCheck? = null,
    ) = directoryOwner.reconcileObservedActivity(observed, fullDirectory)

    fun evictUnavailablePhysicalSession(sid: String) = directoryOwner.evictUnavailablePhysicalSession(sid)

    fun fetchTitle(s: SessionState) = directoryOwner.fetchTitle(s)

    fun captureSubagents(
        s: SessionState,
        turn: LiveTurn,
        completion: NativeCompletion? = null,
    ) = directoryOwner.captureSubagents(s, turn, completion)

    fun watchSubagents(
        s: SessionState,
        restart: Boolean = false,
    ) = directoryOwner.watchSubagents(s, restart)
    val mobileActions =
        rememberMobileActionChat(dashboardAccount, notice = { if (state.logged) state.hint = it }) { profile, newChat ->
            val owner = dashboardAccount ?: return@rememberMobileActionChat null
            val host = MobileActionHost.capture(navigation, profile) ?: return@rememberMobileActionChat null

            fun noBlockingModal(): Boolean =
                !parity.commandPaletteController.visible &&
                    parity.review == null &&
                    parity.stopRequest == null &&
                    !inboxState.showResults &&
                    inboxState.openResult == null
            planMobileChat(
                owner,
                profile,
                newChat,
                state,
                profiles,
                sprint,
                inHost = { host.matches(navigation) && noBlockingModal() },
                inChat = {
                    workspace == null &&
                        navigation.page == HomePage.Chat &&
                        navigation.overlay == null &&
                        noBlockingModal()
                },
                privateSession = { canEditTarget(it) && !isSessionDenied(it) && groups.roomForDraft(it.composerSlot) == null },
                privateDraft = { groups.roomForDraft(state.privateDraftSlot(profile)) == null },
            ) {
                if (!host.matches(navigation)) return@planMobileChat
                if (host is MobileActionHost.GrantsPage) {
                    if (!navigation.closeMatchingOverlay(host.page)) return@planMobileChat
                }
                botPreferences.select(profile)
                nextProfile = profile
                persistence.persist()
                wave2.closeSplit()
                if (drawer.currentValue != DrawerValue.Closed || drawer.targetValue != DrawerValue.Closed) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
                }
                revealDestinationChat()
            }
        }

    fun sendGroup(
        s: SessionState,
        text: String,
        files: List<ComposerAttachment>,
        consumeDraft: Boolean,
        finishEdit: (Boolean) -> Unit = {},
    ): Boolean =
        sendHostedGroupMessage(
            scope = scope,
            appState = state,
            groups = groups,
            session = s,
            text = text,
            files = files,
            consumeDraft = consumeDraft,
            roomSlot = ::roomSlot,
            hasPendingGroupEvent = { inboxState.requestedGroupEvent != null },
            onUnauthorized = ::handle401,
            persist = persistence::persist,
            finishEdit = finishEdit,
        )

    val turnOwnerKey =
        TurnOwnerKey(
            state = state,
            api = api,
            accountKey = accountKey,
            logged = state.logged,
            authGeneration = state.authGeneration,
            gatewayAuthGeneration = api.nativeGateway.authenticationGeneration,
            dashboardAccount = dashboardAccount,
        )
    val directoryPollingRef = remember(turnOwnerKey) { AtomicReference(directoryPolling) }

    fun currentTurnLivePolicy(): TurnLivePolicySnapshot =
        buildRootTurnLivePolicy(
            isForegroundStarted = { activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
            primaryBot = primaryBot,
            dashboardAccount = dashboardAccount,
            minimal = minimal,
            state = state,
            api = api,
            navigation = navigation,
            profiles = profiles,
            sprint = sprint,
            taskAccess = taskAccess,
            directoryRouter = directoryRouter,
            botPreferences = botPreferences,
            personalAccess = personalAccess,
            historyLoader = historyLoader,
            wave2 = wave2,
            referenceAccess = referenceAccess,
            groups = groups,
            canDisplayProfile = ::canDisplayProfile,
            canChat = ::canChat,
            isSessionDenied = ::isSessionDenied,
            crossesForkBoundary = ::crossesForkBoundary,
            canEditTarget = ::canEditTarget,
            roomSlot = ::roomSlot,
            allowsPhoneLocation = { settings, required -> activity.allowsPhoneLocation(settings, required) },
        )

    val turnOrchestrator =
        remember(turnOwnerKey, activity, prefs, scope) {
            createRootTurnOrchestrator(
                state = state,
                accountKey = accountKey,
                initialPolicy = currentTurnLivePolicy(),
                settlementPorts = { accessGuard, ownerIdentity ->
                    buildRootTurnSettlementPorts(
                        accessGuard = accessGuard,
                        ownerIdentity = ownerIdentity,
                        state = state,
                        api = api,
                        scope = scope,
                        prefs = prefs,
                        accountKey = accountKey,
                        directoryPollingRef = directoryPollingRef,
                        sprint = sprint,
                        taskAccess = taskAccess,
                        botPreferences = botPreferences,
                        historyLoader = historyLoader,
                        persistence = persistence,
                        localSearch = localSearch,
                        workgroupStore = workgroupStore,
                        resultInbox = resultInbox,
                        wave2 = wave2,
                        parity = parity,
                        foregroundReplies = foregroundReplies,
                        captureSubagents = ::captureSubagents,
                        watchSubagents = ::watchSubagents,
                        fetchTitle = ::fetchTitle,
                        handle401 = ::handle401,
                    )
                },
                connectPorts = { ownerIdentity ->
                    buildRootTurnConnectPorts(
                        ownerIdentity = ownerIdentity,
                        state = state,
                        api = api,
                        scope = scope,
                        prefs = prefs,
                        accountKey = accountKey,
                        profiles = profiles,
                        sprint = sprint,
                        taskAccess = taskAccess,
                        directoryRouter = directoryRouter,
                        historyLoader = historyLoader,
                        persistence = persistence,
                        localSearch = localSearch,
                        artifactReconciler = artifactReconciler,
                        attachmentStore = attachmentStore,
                        wave2 = wave2,
                        parity = parity,
                        referenceAccess = referenceAccess,
                        chatContracts = chatContracts,
                        canDisplayProfile = ::canDisplayProfile,
                        sessionAliases = ::sessionAliases,
                        branchPrefs = ::branchPrefs,
                        captureSubagents = ::captureSubagents,
                        handle401 = ::handle401,
                    )
                },
                dispatchPorts = {
                    buildRootTurnDispatchPorts(
                        state = state,
                        api = api,
                        scope = scope,
                        prefs = prefs,
                        accountKey = accountKey,
                        mobileActions = mobileActions,
                        profiles = profiles,
                        sprint = sprint,
                        taskAccess = taskAccess,
                        botPreferences = botPreferences,
                        persistence = persistence,
                        attachmentStore = attachmentStore,
                        wave2 = wave2,
                        foregroundReplies = foregroundReplies,
                        chatContracts = chatContracts,
                        preparePhonePromptSnapshot = { settings, first, onOrdinary ->
                            preparePhonePrompt(activity, settings, first = first, onOrdinary = onOrdinary)
                        },
                        effectiveLocaleResources = {
                            val activeLocale = activity.localeManager.effectiveLocale.value
                            activity.forHermesLocale(activeLocale).resources to activeLocale
                        },
                        sendGroup = ::sendGroup,
                        inputHistoryFor = ::inputHistoryFor,
                        handle401 = ::handle401,
                    )
                },
            )
        }
    val turnCommands =
        RootTurnCommands(
            orchestrator = turnOrchestrator,
            state = state,
            historyLoader = historyLoader,
            localSearch = localSearch,
            displaySettings = displaySettings,
            clearSearchMatchesForKeys = searchState::clearSearchMatchesForKeys,
        )
    SideEffect {
        directoryPollingRef.set(directoryPolling)
        turnOrchestrator.publishPolicy(currentTurnLivePolicy())
    }
    DisposableEffect(turnOrchestrator) { onDispose { turnOrchestrator.retire() } }

    val latestIsSessionDenied by rememberUpdatedState(::isSessionDenied)
    val latestCrossesForkBoundary by rememberUpdatedState(::crossesForkBoundary)
    val latestCanDisplayProfile by rememberUpdatedState(::canDisplayProfile)
    val latestCanChat by rememberUpdatedState(::canChat)
    val latestCanListSessions by rememberUpdatedState(::canListSessions)
    val latestNextRoute by rememberUpdatedState(::nextRoute)
    val latestHydrateReadingPosition by rememberUpdatedState { s: SessionState, touch: Boolean ->
        hydrateReadingPosition(s, touch)
    }
    val latestTouchReadingPosition by rememberUpdatedState(::touchReadingPosition)
    val latestWatchSubagents by rememberUpdatedState { s: SessionState ->
        watchSubagents(s)
    }
    val latestObserveDirectorySession by rememberUpdatedState { s: SessionState ->
        turnCommands.observeDirectorySession(s)
    }
    val latestRevealDestinationChat by rememberUpdatedState(::revealDestinationChat)
    val latestSetNextProfile by rememberUpdatedState<(String?) -> Unit> { profile ->
        nextProfile = profile
    }
    val latestSetRequestedLocation by rememberUpdatedState<(TimelineLocation?) -> Unit> { location ->
        inboxState.requestLocation(location)
    }

    fun buildSessionNavigation(): SessionNavigationCoordinator =
        SessionNavigationCoordinator(
            state = state,
            scope = scope,
            directoryRouter = directoryRouter,
            access =
                object : SessionNavigationAccess {
                    override fun nextRoute(): String? = latestNextRoute()

                    override fun canStartChat(profile: String?): Boolean = profiles.canStartChat(profile)

                    override fun canDisplayProfile(profile: String?): Boolean = latestCanDisplayProfile(profile)

                    override fun canListSessions(profile: String?): Boolean = latestCanListSessions(profile)

                    override fun isSessionDenied(session: SessionState): Boolean = latestIsSessionDenied(session)

                    override fun isPhysicalDenied(
                        profile: String?,
                        sessionId: String?,
                    ): Boolean = taskAccess.sessionHidden(profile, sessionId)

                    override fun crossesForkBoundary(session: SessionState): Boolean = latestCrossesForkBoundary(session)
                },
            persistence =
                object : SessionNavigationPersistence {
                    override fun persist(): Boolean = persistence.persist()

                    override fun quarantineForkSession(session: SessionState) = persistence.quarantineForkSession(session)
                },
            groups =
                object : SessionNavigationGroups {
                    override fun bind(
                        draftKey: String,
                        room: HostedGroupRoom,
                    ) = groups.bind(draftKey, room)

                    override fun roomForDraft(draftKey: String): HostedGroupRoom? = groups.roomForDraft(draftKey)
                },
            reading =
                object : SessionNavigationReading {
                    override fun hydrate(
                        session: SessionState,
                        touch: Boolean,
                    ) = latestHydrateReadingPosition(session, touch)

                    override fun touch(session: SessionState) = latestTouchReadingPosition(session)

                    override fun saveNow(session: SessionState) = latestSaveReadingPosition(session)

                    override fun enteringRead(entry: ConversationReads.Entry) {
                        conversationReads.reads.entering(entry)
                    }
                },
            sync =
                object : SessionNavigationSync {
                    override fun requestHistory(session: SessionState) = historyLoader.requestSessionHistory(session)

                    override fun watchSubagents(session: SessionState) = latestWatchSubagents(session)

                    override fun observeDirectorySession(session: SessionState) = latestObserveDirectorySession(session)

                    override suspend fun reconcileObservedCheckpoint(
                        session: SessionState,
                        profile: String,
                        authGen: Int,
                        current: () -> Boolean,
                    ): ObservationReconcileOutcome = observationCoordinator.reconcileObservedCheckpoint(session, profile, authGen, current)
                },
            destination =
                object : SessionNavigationDestination {
                    override fun selectBotProfile(profile: String) = botPreferences.select(profile)

                    override fun setNextProfile(profile: String?) = latestSetNextProfile(profile)

                    override fun setRequestedLocation(location: TimelineLocation?) = latestSetRequestedLocation(location)

                    override fun setBotReturn(returnTo: HermesWorkspace.Settings?) {
                        navigation.botReturn = returnTo
                    }

                    override fun revealDestinationChat() = latestRevealDestinationChat()
                },
        )

    val sessionNavigation =
        remember(
            state,
            state.authGeneration,
            scope,
            directoryRouter,
            persistence,
            groups,
            profiles,
            botPreferences,
            historyLoader,
            observationCoordinator,
            sprint,
            navigation,
        ) {
            buildSessionNavigation()
        }

    fun newChat() = sessionNavigation.newChat()

    fun openBotDraft(
        target: String,
        expectedAuth: Int,
        returnTo: HermesWorkspace.Settings? = null,
    ) {
        sessionNavigation.openBotDraft(target, expectedAuth, returnTo)
    }

    fun draftForGroup(room: HostedGroupRoom): SessionState = sessionNavigation.draftForGroup(room)

    fun selectGroup(target: SessionState) {
        sessionNavigation.selectGroup(target)
    }

    fun openGroup(room: HostedGroupRoom) {
        sessionNavigation.openGroup(room)
    }

    val meetingController =
        rememberWorkgroupMeetingController(
            groupState = groupWorkgroup,
            workgroupStore = workgroupStore,
            groups = groups,
            appState = state,
            canDisplayProfile = ::canDisplayProfile,
            openGroup = ::openGroup,
            revealDestinationChat = ::revealDestinationChat,
            persist = persistence::persist,
        )

    fun showMeeting(
        origin: WorkgroupOrigin,
        suggested: WorkgroupProposal?,
    ) = meetingController.showMeeting(origin, suggested, roomSlot(state.current))

    fun switchTo(key: String) {
        sessionNavigation.switchTo(key)
    }

    fun directorySession(entry: DirectorySession): SessionState = sessionNavigation.directorySession(entry)

    fun selectDirectorySession(
        entry: DirectorySession,
        skipObserve: Boolean = false,
        passive: Boolean = false,
        archived: Boolean = false,
    ) {
        sessionNavigation.selectDirectorySession(entry, skipObserve, passive, archived)
    }

    fun openWorkspaceSession(
        id: String,
        rowId: Long? = null,
        profile: String? = state.current.botProfile,
        draft: String? = null,
        allowRoutineContinuation: Boolean = false,
        sourceHint: String? = null,
        archived: Boolean = false,
        revealChat: Boolean = true,
        beforeOpen: ((SessionState, DirectorySession?) -> Boolean)? = null,
    ): Boolean =
        sessionNavigation.openWorkspaceSession(
            id = id,
            rowId = rowId,
            profile = profile,
            draft = draft,
            allowRoutineContinuation = allowRoutineContinuation,
            sourceHint = sourceHint,
            archived = archived,
            revealChat = revealChat,
            beforeOpen = beforeOpen,
        )

    var pendingLibraryDraft by remember(accountLibrary) { mutableStateOf<LibraryDraft?>(null) }
    val libraryActions =
        accountLibrary.actions(
            fileLink = { parity.fileLink(it, taskAccess) },
            forward =
                if (minimal) {
                    null
                } else {
                    { request ->
                        if (accountLibrary.canRead(request.source)) pendingLibraryDraft = request
                    }
                },
        ) { item ->
            val source = item.group
            if (source != null) {
                accountLibrary.room(item)?.let { room ->
                    openGroup(room)
                    inboxState.requestGroupEvent(GroupEventLocation(room.key, source.eventId))
                    revealDestinationChat()
                }
            } else {
                openWorkspaceSession(item.sessionId, item.messageId, item.profile)
            }
        }

    val searchNetwork = if (instanceUsesRoute) network.epoch else 0L
    val searchHost =
        rememberRootSearchNavigationHost(
            searchState = searchState,
            api = api,
            accountKey = accountKey,
            state = state,
            scope = scope,
            profiles = profiles,
            sprint = sprint,
            taskAccess = taskAccess,
            historyLoader = historyLoader,
            localSearch = localSearch,
            directoryRouter = directoryRouter,
            routes = routes,
            verifiedRoutes = verifiedRoutes,
            networkOnline = networkOnline,
            networkRestricted = networkRestricted,
            searchNetwork = searchNetwork,
            canListSessions = ::canListSessions,
            selectDirectorySession = { entry, skipObserve -> selectDirectorySession(entry, skipObserve = skipObserve) },
            openWorkspaceSession = { id, profile, sourceHint, archived, beforeOpen ->
                openWorkspaceSession(
                    id = id,
                    profile = profile,
                    sourceHint = sourceHint,
                    archived = archived,
                    beforeOpen = beforeOpen,
                )
            },
            revealDestinationChat = ::revealDestinationChat,
            requestLocation = inboxState::requestLocation,
            handle401 = ::handle401,
        )

    // ------------------------------------------------------------ 冷启动恢复

    val latestHoldDesktopDelivery by rememberUpdatedState { s: SessionState ->
        turnCommands.holdDesktopDelivery(s)
    }
    val latestStartNativeRestoring by rememberUpdatedState<suspend (SessionState, String, String) -> Boolean> { s, text, key ->
        turnCommands.restorePending(s, text, key)
    }

    fun buildColdStartRestore(): ColdStartRestoreCoordinator {
        val chatStateAdapter = ChatStateColdStartAdapter(state, prefs)
        return ColdStartRestoreCoordinator(
            prefs = prefs,
            accountKey = accountKey,
            scope = scope,
            persistence = persistence,
            historyLoader = historyLoader,
            observationCoordinator = observationCoordinator,
            sessionHost = chatStateAdapter,
            recovery = chatStateAdapter,
            access =
                object : ColdStartAccessAndRooms {
                    override fun prepareSavedRoom(draftKey: String): (() -> String)? =
                        groups.roomForDraft(draftKey)?.let { room ->
                            {
                                groups.bind(room.key, room)
                                state.groupSession(room.key, room.profile).key
                            }
                        }

                    override fun hasRoomForDraft(draftKey: String): Boolean = groups.roomForDraft(draftKey) != null

                    override fun isPhysicalSessionDenied(
                        profile: String?,
                        sessionId: String?,
                    ): Boolean = sprint.isPhysicalSessionDenied(profile, sessionId)

                    override fun isSessionDenied(session: SessionState): Boolean = latestIsSessionDenied(session)

                    override fun awaitingVerification(session: SessionState): Boolean =
                        profiles.awaitingDirectoryCheck || personalAccess.awaitingRecovery(session)

                    override fun crossesForkBoundary(session: SessionState): Boolean = latestCrossesForkBoundary(session)

                    override fun canDisplayProfile(profile: String?): Boolean = latestCanDisplayProfile(profile)

                    override fun canChat(profile: String?): Boolean = latestCanChat(profile)

                    override fun nextRoute(): String? = latestNextRoute()
                },
            effects =
                object : ColdStartSideEffects {
                    override fun hydrateReadingPosition(
                        session: SessionState,
                        touch: Boolean,
                    ) {
                        latestHydrateReadingPosition(session, touch)
                    }

                    override fun touchReadingPosition(session: SessionState) {
                        latestTouchReadingPosition(session)
                    }

                    override fun watchSubagents(session: SessionState) {
                        latestWatchSubagents(session)
                    }

                    override fun holdDesktopDelivery(session: SessionState) {
                        latestHoldDesktopDelivery(session)
                    }

                    override suspend fun startNativeRestoring(
                        session: SessionState,
                        text: String,
                        key: String,
                    ): Boolean = latestStartNativeRestoring(session, text, key)
                },
        )
    }

    val coldStartRestore =
        remember(
            prefs,
            accountKey,
            state,
            scope,
            persistence,
            historyLoader,
            observationCoordinator,
            groups,
            sprint,
        ) {
            buildColdStartRestore()
        }

    // ------------------------------------------------------------ 副作用

    fun restoreDefaultBot() {
        if (!profiles.directoryVerified) return
        state.restoreDefaultComposer(
            nextRoute()?.takeIf { it in profiles.directory?.profiles.orEmpty() },
            hasSavedEditor = prefs.getString("mo_current_editor:" + accountKey, null) != null,
            groupDraft = groupWorkgroup.inviteGroup || groups.roomForDraft(state.composer.composerSlot) != null,
        )
    }

    DisposableEffect(groups, profiles) {
        onDispose {
            groups.close()
            profiles.close()
        }
    }
    if (state.logged) {
        LaunchedEffect(activity, api, state.authGeneration) {
            val generation = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (!withContext(Dispatchers.IO) { api.hasSession() }) handle401(generation)
            }
        }
        LaunchedEffect(resultInbox) {
            resultInbox.start()
        }
        val preferredBot by rememberUpdatedState(nextProfile)
        val selectedOrigin = activity.dashboard.servers.firstOrNull { it.origin == api.origin }
        RootProfileAndRestoreObserversEffect(
            lifecycleOwner = activity,
            state = state,
            profiles = profiles,
            inviteGroup = groupWorkgroup.inviteGroup,
            verifiedRoutes = verifiedRoutes,
            networkRevision = networkRevision,
            nextProfile = nextProfile,
            selectedBotFilter = selectedBotFilter,
            directoryOwner = directoryOwner,
            evictionCoordinator = evictionCoordinator,
            organization = organization,
            readingPositions = readingPositions,
            capabilityReads = capabilityReads,
            resultInbox = resultInbox,
            groups = groups,
            sprint = sprint,
            workspaces = workspaces,
            localSearch = localSearch,
            wave2 = wave2,
            personalAccess = personalAccess,
            coldStartRestore = coldStartRestore,
            canDisplayProfile = ::canDisplayProfile,
            canListSessions = ::canListSessions,
            canChat = ::canChat,
            onRestoreDefaultBot = ::restoreDefaultBot,
            onClearRevokedSearchMatches = { searchState.clearRevokedSearchMatches(::canDisplayProfile) },
            onClearNextProfile = { nextProfile = null },
            onClearSelectedBotFilter = { selectedBotFilter = null },
            onUnauthorized = ::handle401,
        )
        RootForegroundReadObserversEffect(
            lifecycleOwner = activity,
            api = api,
            state = state,
            profiles = profiles,
            wave2 = wave2,
            workspaces = workspaces,
            groups = groups,
            verifiedRoutes = verifiedRoutes,
            selectedOrigin = selectedOrigin,
            instanceUsesRoute = instanceUsesRoute,
            network = network,
            networkRevision = networkRevision,
            preferredBot = preferredBot,
            connectionState = connectionState,
            branchPrefs = ::branchPrefs,
            onUnauthorized = ::handle401,
        )
        RootQueueDispatchEffect(
            lifecycleOwner = activity,
            api = api,
            state = state,
            taskAccess = taskAccess,
            sprint = sprint,
            directoryOwner = directoryOwner,
            verifiedRoutes = verifiedRoutes,
            networkRevision = networkRevision,
            networkEpoch = network.epoch,
            canChat = ::canChat,
            onCommitTurn = turnCommands::commitTurn,
            onStartQueued = { target, text, key, fromQueue, attachments, consumeDraft ->
                turnCommands.startNative(
                    target,
                    text,
                    key,
                    fromQueue = fromQueue,
                    attachments = attachments,
                    consumeDraft = consumeDraft,
                )
            },
        )
        RootGatewayEventObserversEffect(
            lifecycleOwner = activity,
            api = api,
            state = state,
            profiles = profiles,
            groups = groups,
            sprint = sprint,
            wave2 = wave2,
            taskAccess = taskAccess,
            directoryOwner = directoryOwner,
            verifiedRoutes = verifiedRoutes,
            networkRevision = networkRevision,
            primaryBot = primaryBot,
            canListSessions = ::canListSessions,
            onDirectorySession = ::directorySession,
            onInspectInterrupted = { s, turn, manual -> turnCommands.inspectInterrupted(s, turn, manual = manual) },
            onUnauthorized = ::handle401,
        )
    }


    // 输入区提示 2.5s 自动消失
    LaunchedEffect(state.hint) {
        if (state.hint != null) {
            delay(2500)
            state.hint = null
        }
    }

    // ------------------------------------------------------------ 布局

    val session = state.current
    val webDraft = rememberWebDraftDelivery(accountKey, state, session, taskAccess, attachmentIntake)
    val showSessionHistory = canDisplayProfile(session.botProfile) && !isSessionDenied(session)
    val mixedForkHistory = showSessionHistory && historyLoader.crossesForkBoundary(session)
    val showVerifiedHistory = showSessionHistory && !mixedForkHistory
    val interjection =
        if (showVerifiedHistory && session.live == null && session.queue.steering == null && !session.previewUnavailable) {
            remember(session.messages) { session.messages.lastOrNull { it.localInterjectionOf != null }?.localInterjectionOf }
        } else {
            null
        }
    LaunchedEffect(session, session.historySessionId, interjection) {
        if (state.logged && interjection != null && !isSessionDenied(session)) {
            historyLoader.requestSessionHistory(session, interjection = interjection)
        }
    }
    val canResumeCurrent = showVerifiedHistory && !session.previewUnavailable && canChat(session.botProfile)
    LaunchedEffect(session, session.historySessionId, canResumeCurrent) {
        if (canResumeCurrent &&
            state.logged &&
            session.live == null &&
            session.runJob?.isActive != true &&
            !session.preparingPhonePrompt &&
            (
                session.nativePending != null ||
                    session.observedNative != null ||
                    coldStartRestore.hasDeferredDraft(session) ||
                    (session.lastCreateKey.isNotBlank() && !session.sessionId.isNullOrBlank() && !session.placeholderSid)
            )
        ) {
            coldStartRestore.restorePending(session)
        }
    }
    LaunchedEffect(localSearch, session, session.historySessionId, showSessionHistory, mixedForkHistory) {
        clearRevokedProfileHistory(listOf(session), profiles.awaitingDirectoryCheck, state.turnExecution, ::canDisplayProfile)
        if (!showSessionHistory) {
            historyLoader.evictRevokedProfiles()
            return@LaunchedEffect
        }
        if (mixedForkHistory) return@LaunchedEffect
        val sid = session.historySessionId ?: return@LaunchedEffect
        if (state.logged && session.messages.isEmpty() && session.appliedHistory == null && session.historyError == null) {
            historyLoader.requestSessionHistory(session)
        }
    }
    CachedSessionPreviewEffect(
        session = session,
        profiles = profiles,
        searchKey = localSearch,
        showSessionHistory = showSessionHistory,
        mixedForkHistory = mixedForkHistory,
        isLogged = { state.logged },
        authGeneration = { state.authGeneration },
        isSessionActive = { state.sessions[session.key] === session || state.composer === session },
        canDisplayProfile = ::canDisplayProfile,
        isSessionDenied = ::isSessionDenied,
        crossesForkBoundary = historyLoader::crossesForkBoundary,
        sourceOwner = historyLoader::sourceAt,
        sessionInvalidationEpoch = localSearch::sessionInvalidationEpoch,
        loadPreview = localSearch::historyPreview,
        matchesCurrentOwner = historyLoader::matchesCurrentOwnerForPreview,
    )
    val currentRoomSlot = roomSlot(session)
    val currentRoom = currentRoomSlot?.let(groups::roomForDraft)
    // A setup question has no implicit recipient. Only an empty, authorized private composer
    // in a single-site workspace can offer a direct placement. The user must still tap Add.
    val firstQuestion = sharedContent?.batches?.firstOrNull { it.isFirstQuestion }
    var chooseQuestion by remember(firstQuestion?.id) { mutableStateOf<Boolean?>(null) }
    val questionAuth = state.authGeneration

    val shareLocale = LocalHermesLocale.current

    fun shareAccountLabel(): String = formatShareAccount(api.origin, api.userId, connectionState.accountInfo, shareLocale)

    fun canPlaceQuestion(target: SessionState): Boolean {
        if (firstQuestion == null ||
            dashboardAccount == null ||
            activity.dashboard.account !== dashboardAccount ||
            questionAuth != state.authGeneration ||
            !state.logged ||
            !state.restored ||
            !state.queueRestoreReady ||
            !profiles.directoryVerified ||
            !canChat(target.botProfile) ||
            !canEditTarget(target) ||
            target !== state.composer ||
            state.current !== target ||
            target.hasComposerDraft ||
            target.live != null ||
            target.nativePending != null ||
            target.stale ||
            target.placeholderSid ||
            target.hostedRoomKey != null ||
            groups.roomForDraft(target.composerSlot) != null ||
            target.sessionId != null ||
            isExternalChannelSource(target.sourceChannel)
        ) {
            return false
        }
        return activity.dashboard.servers.none { it.origin != api.origin }
    }
    val questionVisible =
        firstQuestion != null &&
            state.queueRestoreReady &&
            state.restored &&
            navigation.page == HomePage.Chat &&
            workspace == null &&
            currentRoom == null
    val directQuestion = questionVisible && canPlaceQuestion(session)
    val inlineQuestion = questionVisible && (chooseQuestion == false || (chooseQuestion == null && directQuestion))
    LaunchedEffect(currentRoom?.key, state.authGeneration) {
        groupWorkgroup.syncRoomChange(pendingManageRoom, currentRoom?.key)
        pendingManageRoom = null
    }
    LaunchedEffect(session, session.historySessionId, showVerifiedHistory, state.logged) {
        if (!state.logged || !showVerifiedHistory) return@LaunchedEffect
        snapshotFlow { session.readingPositionRevision }
            .drop(1)
            .collectLatest {
                delay(300L)
                saveReadingPositionNow(session)
            }
    }
    DisposableEffect(session, state.logged) {
        onDispose { saveReadingPositionNow(session) }
    }
    val startupProfiles = remember(api, accountKey) { api.phone?.let { BotProfileCache(ctx.applicationContext, accountKey) } }

    fun savePhoneEditor() {
        if (api.phone == null || !state.logged || !state.queueRestoreReady || state.current !== state.composer) return
        val editor = state.composer
        val bot = editor.botProfile ?: return
        if (!canEditTarget(editor) ||
            groups.roomForDraft(editor.composerSlot) != null ||
            bot !in
            api.nativeGateway.knownDirectory
                ?.profiles
                .orEmpty() ||
            sprint.isDirectoryDenied(bot)
        ) {
            return
        }
        val epoch = startupProfiles?.phonePreviewEpoch(bot) ?: return
        savePhoneStartupEditor(prefs, accountKey, state.drafts ?: return, editor, epoch)
    }
    DisposableEffect(activity, state.logged) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    val current = state.current
                    if (api.phone != null && state.logged) {
                        current.flushEditorDraft()
                        if (current.hasComposerDraft) savePhoneEditor()
                    }
                    saveReadingPositionNow(current)
                }
            }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    val activeChatProfile = session.botProfile ?: primaryBot
    val chatConnection = activeChatProfile?.let(chatConnections::get)
    val foreground by activity.lifecycle.currentStateFlow.collectAsState()
    LaunchedEffect(
        state.logged,
        state.authGeneration,
        activeChatProfile,
        showSessionHistory,
        profiles.directoryVerified,
        networkRevision,
        chatConnection,
        foreground.isAtLeast(Lifecycle.State.STARTED),
    ) {
        if (!state.logged || !showSessionHistory || activeChatProfile == null) return@LaunchedEffect
        if (foreground.isAtLeast(Lifecycle.State.STARTED)) {
            refreshCapabilities(activeChatProfile, includeDetails = false)
        }
    }
    val canReadSessionControls =
        state.logged &&
            showVerifiedHistory &&
            currentRoom == null &&
            !session.directoryViewOnly &&
            !isSessionDenied(session) &&
            canChat(activeChatProfile)
    val choicesState = rememberRootChatChoicesState(session, state.authGeneration)
    val explicitControlAttach = remember(session, state.authGeneration) { arrayOfNulls<Triple<String, String, Long>>(1) }

    fun requestExplicitControlAttach(profile: String) {
        val currentSid = session.sessionId?.takeIf(String::isNotBlank) ?: return
        if (session.queue.entries.isEmpty()) {
            explicitControlAttach[0] = Triple(profile, currentSid, taskAccess.routeEpoch)
        }
    }

    // Capability reads require a verified directory. A manual retry while the roster
    // is stale must reach that prerequisite first, without resuming a model change.
    fun recheckModelChoices(
        profile: String,
        auth: Int,
    ) {
        val grant = profiles.avatarGrant(profile)

        fun sameSession() =
            state.logged &&
                state.authGeneration == auth &&
                state.current === session &&
                (session.botProfile ?: profiles.directory?.defaultProfile) == profile &&
                !isSessionDenied(session)

        fun refresh() {
            if (!sameSession() || !profiles.canStartChat(profile) || profiles.avatarGrant(profile) != grant) return
            sprint.parameterErrors.remove(session.key)
            refreshCapabilities(profile, includeDetails = false, manual = true)
            requestExplicitControlAttach(profile)
            choicesState.recheckChoice()
        }
        if (!sameSession()) return
        if (profiles.directoryVerified) {
            refresh()
            return
        }
        val owner = sprint.modelAccess(profile, auth, profiles, grant, ::handle401)
        scope.launch {
            try {
                owner.recheck()
                if (owner.permission == ModelPermission.Current) refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (sameSession() && owner.permission != ModelPermission.Revoked) {
                    val problem =
                        providerOperationProblem(
                            failure,
                            "暂时无法核对 Bot 权限。请重试。",
                            activity.currentHermesResources(),
                        )
                    if (session.sessionId == null) {
                        session.feedback.report(SessionIssue.FirstTurn, problem)
                    } else {
                        sprint.parameterErrors[session.key] = problem
                    }
                }
            } finally {
                owner.retire()
            }
        }
    }

    val pendingChoice = sprint.deferredHints[session.key]
    val applyingChoice = sprint.sessionParameters[session.key]?.applying == true
    LaunchedEffect(session, pendingChoice, session.live?.finished, canReadSessionControls, applyingChoice) {
        if (!canReadSessionControls ||
            applyingChoice ||
            pendingChoice == null ||
            pendingChoice.review == ChoiceReview.Different ||
            session.live?.finished == false
        ) {
            return@LaunchedEffect
        }
        // Completion and the owner's next-turn commit can cross. This is a read only.
        delay(if (pendingChoice.review == ChoiceReview.Waiting) 900 else 250)
        if (sprint.deferredHints[session.key] == pendingChoice) choicesState.recheckChoice()
    }
    LaunchedEffect(
        state.authGeneration,
        session.key,
        session.sessionId,
        session.live?.finished,
        activeChatProfile,
        canReadSessionControls,
        networkRevision,
        chatConnection,
        choicesState.choiceRecheck,
    ) {
        val pendingAttach = explicitControlAttach[0]
        explicitControlAttach[0] = null
        if (!canReadSessionControls) return@LaunchedEffect
        val profile = activeChatProfile ?: return@LaunchedEffect
        val sid = session.sessionId?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val allowAttachNow =
            pendingAttach != null &&
                pendingAttach.first == profile &&
                pendingAttach.second == sid &&
                pendingAttach.third == taskAccess.routeEpoch &&
                session.queue.entries.isEmpty()
        val details = profiles.details[profile]
        val runtimeSummary = capabilitySnapshots[profile]?.runtimeSummary
        val fallbackProvider = details?.provider.orEmpty()
        val fallbackModel = details?.model?.takeIf { it.isNotBlank() } ?: runtimeSummary?.model.orEmpty()
        val visibleIds =
            (
                state.directory
                    .sessions()
                    .filter { it.sessionId.sessionProfile() == profile }
                    .mapTo(mutableSetOf()) { it.storedSessionId.rawSessionId() } +
                    sid
            ).filterNot { taskAccess.sessionHidden(profile, it) }.toSet()
        sprint.refreshSessionControls(
            session = session,
            profile = profile,
            fallbackProvider = fallbackProvider,
            fallbackModel = fallbackModel,
            aliases = sessionAliases(profile, sid),
            authorizedProfiles = verifiedRoutes.toSet(),
            visibleSessionIds = visibleIds,
            authGen = state.authGeneration,
            allowAttach = allowAttachNow,
            onUnauthorized = ::handle401,
            stillVisible = { state.current === session && canChat(profile) && !isSessionDenied(session) },
        )
    }
    val libraryRoute = nextRoute().takeIf(::canDisplayProfile)
    val branchCount =
        rememberRootBranchCount(
            state = state,
            libraryRoute = libraryRoute,
            profiles = profiles,
            canDisplayProfile = ::canDisplayProfile,
            branchPrefs = ::branchPrefs,
        )
    val toolsEditable = canEditTarget(session) && session.allowsTaskTools()
    val transcriptAvailable =
        if (currentRoom == null) {
            showVerifiedHistory
        } else {
            showSessionHistory && currentRoom.created && currentRoom.members.isNotEmpty() && canDisplayProfile(currentRoom.profile)
        }
    val timelineReading =
        remember(
            taskAccess,
            session,
            session.botProfile,
            session.historySessionId,
            session.sessionId,
            session.accessRevision,
            session.historyEpoch,
            showVerifiedHistory,
        ) {
            TimelineReading(
                ctx,
                api,
                state,
                accountKey,
                session,
                sprint,
                taskAccess,
                canRead = {
                    showVerifiedHistory &&
                        canDisplayProfile(session.botProfile) &&
                        !isSessionDenied(session) &&
                        !historyLoader.crossesForkBoundary(session)
                },
                unauthorized = ::handle401,
                resources = { activity.currentHermesResources() },
            )
        }
    val linkTarget = if (showVerifiedHistory) taskAccess.locate(session) else null
    val linkPreviews =
        remember(timelineReading, linkTarget?.owner, linkTarget?.sessionEpoch) {
            linkTarget?.let { SessionLinkPreviews(api, wave2.analytics, scope, it, taskAccess, state, ::handle401) }
        }

    fun revealQuestion(location: TimelineLocation?) {
        if (location != null && timelineReading.current() && location.belongsTo(state.current)) {
            inboxState.requestLocation(location)
        } else if (state.current === session) {
            session.queueNotice = "消息已变化。请重新选择。"
        }
    }

    val transcriptAuth = state.authGeneration
    val transcriptBinding = currentRoomSlot?.let(groups::attachmentScope)
    var transcriptRequest by remember(
        session,
        session.historySessionId,
        session.historyEpoch,
        session.accessRevision,
        session.previewUnavailable,
        session.botProfile,
        currentRoom?.key,
        transcriptBinding,
        transcriptAuth,
        transcriptAvailable,
    ) {
        mutableStateOf<TranscriptRequest?>(null)
    }
    val transcriptTarget =
        if (transcriptAvailable && !session.previewUnavailable) {
            val roomRead = currentRoom?.let(groups::captureRoomRead)
            ConversationTranscriptTarget(session, currentRoom?.key) {
                state.logged &&
                    state.authGeneration == transcriptAuth &&
                    canDisplayProfile(session.botProfile) &&
                    !isSessionDenied(session) &&
                    roomSlot(session)?.let(groups::attachmentScope) == transcriptBinding &&
                    if (currentRoom == null) {
                        !historyLoader.crossesForkBoundary(session)
                    } else {
                        canDisplayProfile(currentRoom.profile) && roomRead?.invoke() == true
                    }
            }
        } else {
            null
        }

    fun openTranscriptTool(tool: TranscriptTool): Boolean =
        transcriptTarget?.open(state.current, transcriptRequest, tool) { transcriptRequest = it } == true

    val inboxItems = rememberInboxItems(state, groups, ::canDisplayProfile, taskAccess, taskAccess::sessionHidden)
    val pendingGroups =
        if (minimal) {
            inboxItems.mapNotNull { it.target as? InboxTarget.Group }.distinctBy { it.room.key }
        } else {
            emptyList()
        }
    val pendingGroupBanner: @Composable () -> Unit = {
        PendingGroupBanner(pendingGroups) { inboxState.requestRooms(pendingGroups.mapTo(mutableSetOf()) { it.room.key }, minimal) }
    }
    val scheduleProfile = currentRoom?.profile ?: session.botProfile ?: nextRoute()
    val resultAccess =
        rememberRootResultAndInboxAccess(
            api = api,
            state = state,
            resultInbox = resultInbox,
            workspaces = workspaces,
            groups = groups,
            profiles = profiles,
            sprint = sprint,
            conversationReads = conversationReads,
            taskAccess = taskAccess,
            wave2 = wave2,
            accountLibrary = accountLibrary,
            timelineReading = timelineReading,
            historyLoader = historyLoader,
            session = session,
            currentRoom = currentRoom,
            currentRoomSlot = currentRoomSlot,
            transcriptAvailable = transcriptAvailable,
            scheduleProfile = scheduleProfile,
            workspace = workspace,
            routes = routes,
            botDirectory = botDirectory,
            onScheduleCacheChanged = { connectionState.bumpScheduleCacheRevision() },
            roomSlot = ::roomSlot,
            inputHistoryGrant = ::inputHistoryGrant,
            canDisplayProfile = ::canDisplayProfile,
            isSessionDenied = ::isSessionDenied,
        )

    fun entryMatchesCurrent(entry: DirectorySession): Boolean =
        directoryRouter.identityIndex().findLocalSession(entry, state.sessions.values) === state.current

    fun localSnapshot(target: SessionState): UnreadSnapshot {
        if (!canListSessions(target.botProfile)) return UnreadSnapshot()
        val match =
            directoryRouter.identityIndex().let { idx ->
                state.directory.sessions().singleOrNull { idx.findLocalSession(it, state.sessions.values) === target }
            }
        return resultAccess.reads.snapshot(target, match, resultAccess::canPresentResult)
    }

    fun openLocalEntryAt(
        entry: ConversationReads.Entry,
        location: TimelineLocation?,
    ): Boolean = sessionNavigation.openLocalEntryAt(entry, location)

    fun openLocalEntry(entry: ConversationReads.Entry): Boolean = sessionNavigation.openLocalEntry(entry)

    BindRelayNotifications(
        activity,
        dashboardAccount,
        state,
        inboxState.noticeOpenings,
        directoryReady = profiles.directoryVerified || profiles.directoryDenied || profiles.directoryError.isNotBlank(),
        mayLeave = scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane(),
        allowed = { bot, id ->
            profiles.directoryVerified &&
                !profiles.directoryDenied &&
                canListSessions(bot) &&
                !taskAccess.sessionHidden(bot, id)
        },
        capture = { bot, id ->
            val key = profileSessionKey(bot, id)
            val index = directoryRouter.identityIndex()
            val target = index.findLocalSession(bot, id, localArchive = false, state.sessions.values)
            val directory =
                state.directory.sessions().singleOrNull {
                    key in index.normalizedForRouting(it).routingKeys(index.forkChildKeys)
                }
            if (canListSessions(bot)) resultAccess.reads.snapshot(target, directory, resultAccess::canPresentResult) else UnreadSnapshot()
        },
    ) { bot, info, snapshot ->
        val opened =
            openWorkspaceSession(info.id, profile = bot, sourceHint = info.source) { target, directory ->
                target.botProfile == bot &&
                    target.hostedRoomKey == null &&
                    !target.previewUnavailable &&
                    !isSessionDenied(target) &&
                    (!isExternalChannelSource(target.sourceChannel) || target.sourceChannel == info.source) &&
                    directory?.archived != true &&
                    directory?.allKnownKeys()?.any { taskAccess.sessionHidden(bot, it) } != true
            }
        if (opened) resultAccess.reads.entering(state.current, snapshot)
        opened
    }
    RootQuickReplyReturnEffect(
        activity = activity,
        dashboardAccount = dashboardAccount,
        state = state,
        profiles = profiles,
        taskAccess = taskAccess,
        noticeOpenings = inboxState.noticeOpenings,
        canListSessions = ::canListSessions,
        isSessionDenied = ::isSessionDenied,
        openWorkspaceSession = { id, profile, beforeOpen ->
            openWorkspaceSession(id = id, profile = profile, beforeOpen = beforeOpen)
        },
    )
    RootAgentProgressJumpEffect(
        activity = activity,
        accountKey = accountKey,
        api = api,
        state = state,
        profiles = profiles,
        parity = parity,
        taskAccess = taskAccess,
        scheduleNavigation = scheduleNavigation,
        noticeOpenings = inboxState.noticeOpenings,
        verifiedRoutes = verifiedRoutes,
        canListSessions = ::canListSessions,
        isSessionDenied = ::isSessionDenied,
        localSnapshot = ::localSnapshot,
        openLocalEntry = ::openLocalEntry,
        openWorkspaceSession = { id, profile, beforeOpen ->
            openWorkspaceSession(id = id, profile = profile, beforeOpen = beforeOpen)
        },
    )

    val resultCoordinator =
        rememberRootResultAndInboxCoordinator(
            inboxState = inboxState,
            access = resultAccess,
            activity = activity,
            scope = scope,
            state = state,
            resultInbox = resultInbox,
            groups = groups,
            profiles = profiles,
            taskAccess = taskAccess,
            parity = parity,
            navigation = navigation,
            scheduleNavigation = scheduleNavigation,
            organization = organization,
            personalAccess = personalAccess,
            minimal = minimal,
            verifiedRoutes = verifiedRoutes,
            inboxItems = inboxItems,
            branchCount = branchCount,
            scheduleCacheRevision = connectionState.scheduleCacheRevision,
            networkOnline = networkOnline,
            networkRestricted = networkRestricted,
            canChat = ::canChat,
            canListSessions = ::canListSessions,
            canEditTarget = ::canEditTarget,
            canDisplayProfile = ::canDisplayProfile,
            isSessionDenied = ::isSessionDenied,
            currentForkParentMap = { currentForkParentMap() },
            openBotDraft = { target, auth -> openBotDraft(target, auth) },
            openWorkspaceSession = { id, rowId, profile, sourceHint, beforeOpen ->
                openWorkspaceSession(
                    id = id,
                    rowId = rowId,
                    profile = profile,
                    sourceHint = sourceHint,
                    beforeOpen = beforeOpen,
                )
            },
            selectGroup = ::selectGroup,
            draftForGroup = ::draftForGroup,
            revealDestinationChat = ::revealDestinationChat,
            handle401 = ::handle401,
        )
    RootResultDetailsAndHistoryOverlays(
        inboxState = inboxState,
        access = resultAccess,
        coordinator = resultCoordinator,
        activity = activity,
        dashboardAccount = dashboardAccount,
        state = state,
        resultInbox = resultInbox,
        profiles = profiles,
        sprint = sprint,
        groups = groups,
        markers = markers,
        taskAccess = taskAccess,
        directoryRouter = directoryRouter,
        session = session,
        currentRoom = currentRoom,
        inboxItems = inboxItems,
        minimal = minimal,
        canDisplayProfile = ::canDisplayProfile,
        canListSessions = ::canListSessions,
        isSessionDenied = ::isSessionDenied,
        localSnapshot = ::localSnapshot,
        evictUnavailablePhysicalSession = ::evictUnavailablePhysicalSession,
    )
    RootParityReviewOverlay(
        inboxState = inboxState,
        parity = parity,
        state = state,
        taskAccess = taskAccess,
        navigation = navigation,
        scheduleNavigation = scheduleNavigation,
        scope = scope,
        markers = markers,
        accountLibrary = accountLibrary,
        chatContracts = chatContracts,
        minimal = minimal,
        approvalJobSelections = approvalJobSelections,
        accountKey = accountKey,
        canChat = ::canChat,
        isSessionDenied = ::isSessionDenied,
        localSnapshot = ::localSnapshot,
        openLocalEntry = ::openLocalEntry,
        openWorkspaceSession = { id, rowId, profile, sourceHint, beforeOpen ->
            openWorkspaceSession(
                id = id,
                rowId = rowId,
                profile = profile,
                sourceHint = sourceHint,
                beforeOpen = beforeOpen,
            )
        },
    )
    val memberApprovalState =
        rememberGroupMemberApprovalState(profiles, currentRoom?.key) { hint ->
            state.hint = hint
        }
    val approvalMemberId = memberApprovalState.memberId

    fun openMemberApproval(member: HostedGroupMember) {
        memberApprovalState.open(
            member = member,
            activeRoom = currentRoom,
            slot = currentRoomSlot,
            groups = groups,
            taskAccess = taskAccess,
            isCurrentSession = { state.current === session },
            onHint = { state.hint = it },
        )
    }
    val approvalActive = memberApprovalState.isActive()
    val roomProfile = currentRoom?.profile ?: session.botProfile ?: nextRoute() ?: primaryBot
    val forkClicks = remember(state, state.authGeneration) { ForkClickWindow() }
    val forkAction =
        remember(prefs, session, state.authGeneration) {
            DirectForkAction(
                ParallelStore(branchPrefs(session.botProfile)),
                api.parallelBackend(api.nativeGateway.forSession(session.botProfile)),
                forkClicks,
            )
        }
    DisposableEffect(forkAction) { onDispose { forkAction.leave() } }
    val forkContext =
        listOfNotNull(session.sessionId, session.storedSessionId).firstOrNull { id ->
            val qualified = profileSessionKey(session.botProfile, id)
            forkLinks.any { it.childSessionId == qualified || it.parentSessionId == qualified || it.parentAlias == qualified }
        }

    val forkState = rememberQuestionForkState(forkAction, taskAccess, session.historySessionId)
    val planSubmitter =
        remember(state, profiles, taskAccess, directoryRouter, persistence, api, accountKey, turnOrchestrator) {
            createParallelPlanSubmitter(
                state = state,
                profiles = profiles,
                taskAccess = taskAccess,
                directoryRouter = directoryRouter,
                persistence = persistence,
                branchPrefs = ::branchPrefs,
                canChat = ::canChat,
                startNative = { target, text, key ->
                    turnCommands.sendPlainText(target, text, key)
                },
            )
        }

    val forkCoordinator =
        rememberRootForkAndInquiryCoordinator(
            state = state,
            session = session,
            accountKey = accountKey,
            prefs = prefs,
            navigation = navigation,
            taskAccess = taskAccess,
            sprint = sprint,
            workspaces = workspaces,
            groups = groups,
            wave2 = wave2,
            botPreferences = botPreferences,
            persistence = persistence,
            forkAction = forkAction,
            forkState = forkState,
            forkContext = forkContext,
            chatContracts = chatContracts,
            minimal = minimal,
            canChat = ::canChat,
            canEditTarget = ::canEditTarget,
            onNextProfile = { nextProfile = it },
            openWorkspaceSession = { id, rowId, profile, draft, beforeOpen ->
                openWorkspaceSession(
                    id = id,
                    rowId = rowId,
                    profile = profile,
                    draft = draft,
                    beforeOpen = beforeOpen,
                )
            },
            revealDestinationChat = ::revealDestinationChat,
            handle401 = ::handle401,
        )

    val homeMotion = rememberSlidingMotion(navigation.tab.ordinal)
    var pendingStandard by remember(navigation, usageMode) { mutableStateOf<StandardModeDestination?>(null) }

    fun actionLabel(
        @StringRes resId: Int,
    ): (Resources) -> String = { it.getString(resId) }

    fun inStandardMode(
        label: (Resources) -> String,
        shortcutOrigin: NavigationOrigin? = null,
        ready: () -> Boolean = { true },
        open: () -> Unit,
    ) {
        if (!state.logged || state.authGeneration != navigation.generation) return
        if (minimal) pendingStandard = StandardModeDestination(label, state.current, shortcutOrigin, ready, open) else open()
    }

    fun openSearch() = inStandardMode(actionLabel(R.string.parity_setup_search)) { parity.commandPaletteController.open() }

    fun openDirectory() = inStandardMode(actionLabel(R.string.parity_menu_directory), open = parity::openDirectory)

    fun canChangeTab(): Boolean = scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane()

    fun addKanbanQuote(
        origin: NavigationOverlay.Page?,
        target: SessionState,
        text: String,
        original: Boolean,
    ): Boolean =
        navigation.appendKanbanQuote(
            origin,
            target,
            state.current,
            text,
            original,
            ::canEditTarget,
            ::canChangeTab,
            ::revealDestinationChat,
        ) { reason ->
            val message = activity.forHermesLocale(activity.localeManager.effectiveLocale.value).resources.getString(reason)
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        }

    fun navigateTab(tab: HomeTab) {
        if (!state.logged || state.authGeneration != navigation.generation || !canChangeTab()) return

        fun select() {
            if (navigation.page == HomePage.Chat) saveReadingPositionNow(state.current)
            forkAction.leave()
            wave2.closeSplit()
            scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
            navigation.selectTab(tab, nextRoute())
        }
        if (tab == HomeTab.Management) select() else inStandardMode(actionLabel(tab.titleRes), open = ::select)
    }

    fun chooseRecentPrivate() = sessionNavigation.chooseRecentPrivate()

    fun changeMode(
        mode: UsageMode,
        keepDestination: Boolean = false,
    ) {
        if (usageMode == mode) return
        navigation.viaHistory = false
        saveReadingPositionNow(state.current)
        if (mode == UsageMode.Minimal) {
            navigation.standardPage = navigation.page
            navigation.standardSession = state.currentKey
            navigation.page = HomePage.Chat
            chooseRecentPrivate()
            wave2.closeSplit()
        } else {
            if (!keepDestination) {
                val previous = navigation.standardSession?.let { state.sessions[it] }
                if (previous != null && canDisplayProfile(previous.botProfile) && !isSessionDenied(previous)) switchTo(previous.key)
                navigation.page = navigation.standardPage ?: HomePage.Messages
            } else {
                navigation.page = HomePage.Chat
                navigation.backTo = HomePage.Messages
            }
            navigation.standardSession = null
            navigation.standardPage = null
        }
        botPreferences.setUsageMode(mode)
        workspace = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
    }

    pendingStandard?.let { target ->
        StandardModeRequest(
            target.message(LocalResources.current),
            onCancel = { if (pendingStandard === target) pendingStandard = null },
            onContinue = {
                if (pendingStandard === target) {
                    pendingStandard = null
                    if (state.logged && state.authGeneration == navigation.generation) {
                        target.continueOnce(navigation, state.current) {
                            changeMode(UsageMode.Standard, keepDestination = true)
                        }
                    }
                }
            },
        )
    }

    RootHiddenResultAndRoomsHost(
        inboxState = inboxState,
        coordinator = resultCoordinator,
        resultInbox = resultInbox,
        groups = groups,
        navigation = navigation,
        minimal = minimal,
        pendingGroups = pendingGroups,
        canDisplayProfile = ::canDisplayProfile,
        changeMode = ::changeMode,
        openGroup = ::openGroup,
    )

    val startupModeState = rememberRootStartupModeState(state, accountKey, state.authGeneration)
    MinimalStartupModeEffect(
        startupModeState = startupModeState,
        state = state,
        profiles = profiles,
        prefs = prefs,
        accountKey = accountKey,
        minimal = minimal,
        usageMode = usageMode,
        navigation = navigation,
        initialPage = initialPage,
        inboxState = inboxState,
        chooseRecentPrivate = ::chooseRecentPrivate,
        savePhoneEditor = ::savePhoneEditor,
    )
    PhoneStartupHandoffEffect(
        dashboardAccount = dashboardAccount,
        currentDashboardAccount = { activity.dashboard.account },
        lastInteractionAt = { activity.lastInteractionAt },
        state = state,
        api = api,
        accountKey = accountKey,
        session = session,
        profiles = profiles,
        startupProfiles = startupProfiles,
        sprint = sprint,
        personalAccess = personalAccess,
        taskAccess = taskAccess,
        groups = groups,
        resultLock = resultCoordinator.resultLock,
        foreground = foreground,
        canDisplayProfile = ::canDisplayProfile,
        isSessionDenied = ::isSessionDenied,
        roomSlot = ::roomSlot,
        saveReadingPositionNow = ::saveReadingPositionNow,
    )
    StartupTaskDestinationEffect(
        dashboardAccount = dashboardAccount,
        currentDashboardAccount = { activity.dashboard.account },
        startupModeChecked = startupModeState.checked,
        directoryVerified = profiles.directoryVerified,
        state = state,
        taskAccess = taskAccess,
        navigation = navigation,
        scheduleNavigation = scheduleNavigation,
        inboxState = inboxState,
        isSessionDenied = ::isSessionDenied,
        openWorkspaceSession = { id, profile, sourceHint, beforeOpen ->
            openWorkspaceSession(id, profile = profile, sourceHint = sourceHint, beforeOpen = beforeOpen)
        },
    )
    LaunchedEffect(navigation.page, workspace, directoryPolling) {
        val listVisible = navigation.page == HomePage.Messages || navigation.page == HomePage.History
        val activityVisible = (workspace as? HermesWorkspace.Directory)?.tab == HomeTab.Activity
        directoryPolling.drawer(listVisible && workspace == null || activityVisible || drawer.isOpen)
    }


    val batchLogin = state.authGeneration
    val batchAccess =
        conversationBatchAccess(
            api,
            state,
            profiles,
            sprint,
            taskAccess,
            organization,
            changed = { profile -> directoryPolling.changed(profile) },
            deleted = { profile, removed ->
                if (taskAccess.active && state.authGeneration == batchLogin) {
                    sprint.forgetDeletedSessions(profile, removed, batchLogin, ::handle401)
                    evictDeletedRootSessions(
                        profile = profile,
                        deletedIds = removed,
                        accountKey = accountKey,
                        serverOrigin = api.origin.toString(),
                        state = state,
                        localSearch = localSearch,
                        historyLoader = historyLoader,
                        sprint = sprint,
                        organization = organization,
                        resultInbox = resultInbox,
                        archives = archives,
                        readingPositions = readingPositions,
                        wave2 = wave2,
                        artifactTracker = parity.artifactTracker,
                        directoryPolling = directoryPolling,
                        persistence = persistence,
                        currentForkChildKeys = ::currentForkChildKeys,
                        currentForkParentMap = ::currentForkParentMap,
                        currentArchivedEntries = ::currentArchivedEntries,
                        clearSearchMatchesForKeys = searchState::clearSearchMatchesForKeys,
                        onNewChat = ::newChat,
                    )
                }
            },
            unauthorized = ::handle401,
        )

    fun backToMessages() {
        if (paletteConversation === state.current && !minimal && taskAccess.active) {
            paletteConversation = null
            parity.commandPaletteController.resumeResults()
            return
        }
        saveReadingPositionNow(state.current)
        forkAction.leave()
        val schedule = navigation.scheduleReturn
        val library = navigation.libraryReturn
        val bot = navigation.botReturn
        navigation.backFromChat()
        if (schedule != null && schedule in verifiedRoutes) {
            navigation.resumeDetail(HermesWorkspace.Schedule(sourceProfile = schedule))
        } else if (library != null && canDisplayProfile(library.profile)) {
            navigation.resumeDetail(library)
        } else if (bot != null && canDisplayProfile(bot.profile)) {
            workspace = bot
        }
    }
    BackHandler(
        navigation.page == HomePage.Chat &&
            (navigation.canReturnFromChat(minimal) || !minimal && paletteConversation === state.current) &&
            !multiSelectDeleteMode &&
            workspace == null &&
            !drawer.isOpen &&
            !groupWorkgroup.hasBackBlockingSheet,
    ) { backToMessages() }
    val guideRequests by parity.serverRequestRouter.pendingRequests.collectAsState()
    val updatePanel = rememberRootUpdatePanelState(api.origin.toString(), state.authGeneration)

    fun showQuestionPicker(): Boolean =
        !inlineQuestion &&
            chooseQuestion != false &&
            state.restored &&
            navigation.page == HomePage.Chat &&
            workspace == null &&
            (profiles.directoryVerified || chooseQuestion == true)

    var activityPreview by remember(navigation, workspace, taskAccess) { mutableStateOf<WorkspaceTaskPreview?>(null) }
    activityPreview?.let { preview ->
        WorkspaceTaskPreviewSheet(preview) { if (activityPreview === preview) activityPreview = null }
    }

    fun hasPendingReview(): Boolean =
        activityPreview != null ||
            groupWorkgroup.hasPendingOverlay ||
            activity.pendingParityAction != null ||
            activity.assistDraft != null ||
            pendingLibraryDraft != null ||
            sharedContent.receiverVisible(showQuestionPicker()) ||
            approvalMemberId != null ||
            sprint.pendingModelConfirmFor(session) != null ||
            pendingStandard != null ||
            accountSwitch.isSwitching ||
            updatePanel.open ||
            inboxState.showResults ||
            inboxState.openResult != null ||
            inboxState.requestedResult != null ||
            transcriptRequest != null

    val guideEligible by rememberUpdatedState<() -> Boolean> {
        state.logged &&
            state.current === session &&
            profiles.directoryVerified &&
            showSessionHistory &&
            (workspace == null || navigation.atRoot) &&
            !multiSelectDeleteMode &&
            !hasPendingReview() &&
            inboxState.requestedPrompt == null &&
            state.hint == null &&
            guideRequests.isEmpty() &&
            !wave2.splitState.composerFocused &&
            parity.allowsGuidance() &&
            session.allowsGuidance()
    }
    val guidance =
        remember(parity, state.authGeneration, session, session.accessRevision, currentRoom?.key, navigation.page, navigation.tab) {
            val generation = state.authGeneration
            val access = session.accessRevision
            GuidanceHost(
                store = parity.onboardingStore,
                eligible = { generation == state.authGeneration && access == session.accessRevision && guideEligible() },
            )
        }
    WorkspaceShell(
        profiles = profiles,
        library = accountLibrary,
        mobileActions = mobileActions,
        guidance = guidance,
        navigation = navigation,
        reads = resultAccess.reads,
        motion = homeMotion,
        covered =
            multiSelectDeleteMode ||
                activityPreview != null ||
                parity.review != null ||
                inboxState.openResult != null ||
                transcriptRequest != null ||
                wave2.splitState.activePane != null ||
                minimal &&
                workspace == null,
        onSelect = ::navigateTab,
        onSearch = ::openSearch,
        onDirectory = { inStandardMode(actionLabel(R.string.parity_setup_shortcuts), open = parity::openKeyboardHelp) },
        allowShortcuts = {
            !hasPendingReview() &&
                !parity.commandPaletteController.visible &&
                parity.review == null &&
                parity.stopRequest == null &&
                parity.errorRecoveryController.activeReport == null &&
                (navigation.page != HomePage.Chat || session.composerEditor.composition == null)
        },
    ) {
        val directoryContent: @Composable (HomeTab) -> Unit
        if (state.logged) {
            val uiAuth = state.authGeneration
            val botFilterOptions =
                verifiedRoutes.map { profile ->
                    SidebarBotFilterOption(
                        profile = profile,
                        label = profiles.summaries[profile]?.label?.takeIf { it.isNotBlank() } ?: profile,
                        avatar = profiles.avatars[profile],
                    )
                }
            val allCloudArchived =
                sprint.archivedEntries.values
                    .flatten()
                    .filter { canListSessions(it.sessionId.sessionProfile()) }
            val archivedIndex = SessionIdentityIndex.from(state.directory, allCloudArchived, forkLinks)
            val archivedForkChildKeys = archivedIndex.forkChildKeys
            val archiveReview = archivedIndex.archiveReviewKeys(state.directory, allCloudArchived)
            val cloudArchivedItems =
                archivedIndex
                    .mergedArchivedEntries(allCloudArchived)
                    .map { entry ->
                        val routed = archivedIndex.normalizedForRouting(entry)
                        val local = archivedIndex.findLocalSession(routed, state.sessions.values)
                        val routingIds = routed.routingKeys(archivedForkChildKeys, archivedIndex.forkParentsByChild)
                        val review = archiveReview[archivedIndex.canonicalKey(entry)]
                        val accessIds =
                            entry.branchAccessKeys(routed, archivedForkChildKeys, archivedIndex.forkParentsByChild) +
                                review?.access.orEmpty()
                        val deletionIds = entry.allKnownKeys() + review?.deletion.orEmpty()
                        val typedStatus = local?.displayStatus() ?: SessionDisplayStatus.ReadOnly
                        SessionSidebarItem(
                            key = sidebarSessionKey(archivedIndex.stableSidebarId(routed), local),
                            title = routed.title,
                            status = typedStatus.label,
                            selected = currentRoom?.created != true && local?.key == state.currentKey,
                            lastActiveAt = routed.lastActiveAt,
                            onSelect = {
                                val bot = routed.sessionId.sessionProfile()
                                if (state.authGeneration == uiAuth &&
                                    canListSessions(bot) &&
                                    accessIds.none { it.sessionProfile() != bot || taskAccess.sessionHidden(bot, it) }
                                ) {
                                    val snapshot = resultAccess.reads.snapshot(local, routed, resultAccess::canPresentResult)
                                    selectDirectorySession(routed, skipObserve = true, archived = true)
                                    revealDestinationChat()
                                    if (entryMatchesCurrent(routed)) {
                                        resultAccess.reads.entering(state.current, snapshot)
                                    }
                                }
                            },
                            directoryEntry = routed,
                            sessionIds = routingIds,
                            reviewAliases = accessIds - routingIds,
                            deletionAliases = deletionIds - accessIds,
                            localHistoryKey = local?.sidebarHistoryKey(),
                            profileName = routed.sessionId.sessionProfile(),
                            sourceChannel = routed.source,
                            cloudPinned = routed.pinned,
                            cloudArchived = true,
                            hasLocalDraft = local?.hasComposerDraft == true,
                            displayStatus = typedStatus,
                            isFork = archivedIndex.isFork(routed),
                        )
                    }

            val shelves =
                ShelfActions(
                    archives,
                    organization,
                    sprint,
                    uiAuth,
                    profiles::avatarGrant,
                    directoryIssue = {
                        when {
                            profiles.directoryDenied || profiles.loginExpired -> ControlIssue.Denied
                            networkRestricted -> ControlIssue.Restricted
                            !networkOnline -> ControlIssue.Offline
                            profiles.directoryVerified -> null
                            else -> ControlIssue.Unknown
                        }
                    },
                    allowed = { target ->
                        state.logged &&
                            state.authGeneration == uiAuth &&
                            canDisplayProfile(target.profile) &&
                            (
                                !target.group ||
                                    groups.rooms.any {
                                        it.key == target.id && it.profile == target.profile && groups.canReadRoom(it)
                                    }
                            )
                    },
                    changed = { profile -> directoryPolling.changed(profile) },
                    onUnauthorized = ::handle401,
                )
            val titleServices = api.services
            val renameRoute = titleServices.captureTitleRoute()
            val editRows =
                SessionEditRows(state, sprint.archivedEntries, cloudArchivedItems) { profile ->
                    state.logged &&
                        state.authGeneration == uiAuth &&
                        !profiles.loginExpired &&
                        !profiles.directoryDenied &&
                        canListSessions(profile) &&
                        profiles.avatarGrant(profile) != null
                }
            val sidebarMutations =
                SidebarMutationCallbacks(
                    currentRow = editRows::current,
                    onRename = { item, newTitle ->
                        sprint.renameRemoteSession(
                            item = item,
                            newTitle = newTitle,
                            authGen = uiAuth,
                            retained = api.captureTitleAccess(item.resolvedProfileName(), profiles),
                            writable = {
                                profiles.directoryVerified &&
                                    !profiles.directoryDenied &&
                                    !profiles.loginExpired &&
                                    api.services === titleServices &&
                                    renameRoute()
                            },
                            onUpdated = { profile, physicalId, updatedTitle ->
                                state.confirmChatTitle(profile, physicalId, updatedTitle, sprint.archivedEntries)
                                searchHost.sessionQuery.titleUpdates.confirmed(profile, physicalId, updatedTitle)
                                directoryPolling.changed(profile)
                            },
                            onUnauthorized = ::handle401,
                        )
                    },
                    onDelete = { item ->
                        sprint.deleteRemoteSession(
                            item = item,
                            authGen = uiAuth,
                            access = batchAccess,
                            onHint = { state.hint = it },
                        )
                    },
                    onCloudPin = shelves::pin,
                    onCloudArchive = shelves::archive,
                    onGroupArchive = shelves::archive,
                    retainEdit = { profile, keys ->
                        val grant = profiles.avatarGrant(profile)
                        val retained = sprint.captureSessionRecheck(profile, keys)
                        val current: () -> Boolean = {
                            taskAccess.active &&
                                grant != null &&
                                profiles.avatarGrant(profile) == grant &&
                                !sprint.isDirectoryDenied(profile) &&
                                retained()
                        }
                        current
                    },
                    shelfIssue = shelves::issue,
                )
            val currentServerOriginKey = api.origin.toString()
            val localPhoneName = stringResource(R.string.parity_top_this_phone)
            val savedSidebarServers =
                activity.dashboard.phoneQuickEntry(localPhoneName) +
                    activity.dashboard.servers.map { srv ->
                        SidebarServerQuickOption(
                            originKey = srv.originKey,
                            name = activity.dashboard.label(srv) ?: srv.display.removePrefix("https://"),
                            address = srv.display,
                            health = wave2.serverHealthByOrigin[srv.originKey],
                            isCurrent = srv.originKey == currentServerOriginKey,
                            healthCheck = wave2.serverChecksByOrigin[srv.originKey] ?: ServerCheck(),
                        )
                    }
            val currentInstanceName =
                savedSidebarServers.firstOrNull { it.isCurrent }?.name?.takeIf(String::isNotBlank)
                    ?: if (api.phone != null) localPhoneName else api.origin.host
            val switcher =
                ServerSwitcher(
                    savedSidebarServers,
                    refresh = { wave2.refreshStaleHealth(activity.dashboard.servers, uiAuth) },
                    select = accountSwitch::selectSavedServer,
                    manage = {
                        workspace =
                            HermesWorkspace.Settings(
                                profile = nextProfile ?: primaryBot,
                                initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
                            )
                    },
                )
            val pendingIndex = directoryRouter.identityIndex()
            val pendingApprovalSessionKeys =
                buildSet {
                    for (s in state.sessions.values) {
                        if (s.live?.hasOpenApproval == true) {
                            addAll(s.pendingApprovalKeys(pendingIndex))
                        }
                    }
                    for (room in groups.rooms) {
                        if (room.needsAction) add(room.key)
                    }
                }
            val runningQualifiedIds =
                state.sessions.values
                    .filter { it.live?.finished == false || it.runJob?.isActive == true }
                    .mapNotNull { s ->
                        if (pendingIndex.crossesForkBoundary(s)) return@mapNotNull null
                        val sid = s.sessionId ?: s.storedSessionId ?: return@mapNotNull null
                        profileSessionKey(s.botProfile, sid)
                    }.toSet()
            val openLocal: (String) -> Unit = { key ->
                val target = state.sessions[key] ?: state.composer.takeIf { it.key == key }
                if (target != null) openLocalEntry(ConversationReads.Entry(target, localSnapshot(target)))
            }
            val openDirect: (DirectorySession) -> Unit = { entry ->
                val directIndex = directoryRouter.identityIndex()
                val routed = directIndex.normalizedForRouting(entry)
                val owner = routed.sessionId.sessionProfile()
                if (state.logged &&
                    state.authGeneration == uiAuth &&
                    canListSessions(owner) &&
                    entry.branchAccessKeys(routed, directIndex.forkChildKeys, directIndex.forkParentsByChild).none {
                        it.sessionProfile() != owner || taskAccess.sessionHidden(owner, it)
                    }
                ) {
                    val snapshot =
                        resultAccess.reads.snapshot(
                            directIndex.findLocalSession(routed, state.sessions.values),
                            routed,
                            resultAccess::canPresentResult,
                        )
                    selectDirectorySession(routed, archived = routed.archived)
                    revealDestinationChat()
                    if (entryMatchesCurrent(routed)) {
                        resultAccess.reads.entering(state.current, snapshot)
                    }
                }
            }
            val openRoom: (HostedGroupRoom) -> Unit = { room ->
                if (canDisplayProfile(room.profile) && groups.canReadRoom(room)) {
                    val snapshot = resultAccess.reads.snapshot(room, groups.history(room))
                    openGroup(room)
                    revealDestinationChat()
                    if (state.current.hostedRoomKey == room.key) resultAccess.reads.entering(state.current, snapshot)
                }
            }

            fun openMessage(row: MessageFeedRow) {
                val target = row.item
                if (!state.logged ||
                    state.authGeneration != uiAuth ||
                    !canDisplayProfile(row.profile) ||
                    (row.room == null && !canListSessions(row.profile)) ||
                    !row.canOpenConversation(taskAccess::sessionHidden)
                ) {
                    return
                }
                val snapshot = resultAccess.reads.snapshot(row)
                target.onSelect()
                if (navigation.page != HomePage.Chat || !row.namesDestination(state.current)) return
                resultAccess.reads.entering(state.current, snapshot)
                if (row.archived && row.room == null) {
                    state.current.applyArchivedWritePolicy(directoryRouter.identityIndex().crossesForkBoundary(state.current))
                }
                if (row.summary.status == MessageStatus.Waiting) {
                    val pending =
                        inboxItems.map { it.target }.firstOrNull {
                            when (it) {
                                is InboxTarget.Prompt -> it.sessionKey == state.currentKey
                                is InboxTarget.Group -> it.room.key == row.room?.key
                                is InboxTarget.Directory -> it.entry.sessionId in target.sessionIds
                            }
                        }
                    when (pending) {
                        is InboxTarget.Prompt -> inboxState.requestPrompt(pending)
                        is InboxTarget.Group -> inboxState.requestGroupAction(pending)
                        is InboxTarget.Directory -> inboxState.requestPrompt(InboxTarget.Prompt(state.currentKey))
                        null -> Unit
                    }
                }
            }
            val minimalBlocked =
                minimal && (currentRoom != null || session.hostedRoomKey != null || isExternalChannelSource(session.sourceChannel))
            val projectAccess =
                ProjectSessionAccess(
                    api.nativeGateway,
                    profiles,
                    sprint,
                    current = { profile ->
                        state.logged &&
                            state.authGeneration == uiAuth &&
                            profiles.directoryVerified &&
                            canListSessions(profile)
                    },
                    sharingUnavailable = { wave2.hermesFeatures(api).sharingIssue(api.identity != null) },
                    changed = { profile -> directoryPolling.changed(profile) },
                )
            val catalog =
                rememberInboxProjects(
                    api.nativeGateway,
                    profiles,
                    verifiedRoutes,
                    projectAccess,
                    required = navigation.page == HomePage.Projects || navigation.projectFilter != null || drawer.isOpen,
                    onUnauthorized = { handle401(uiAuth) },
                )
            SideEffect { paletteCatalog = catalog }
            val widget = rememberWorkspaceWidgetEnabled(activity, dashboardAccount)
            val showFeed = navigation.page != HomePage.Chat
            val wideRecents =
                supportsPersistentRecents(
                    HermesDesign.windowProfile.metrics.viewportWidthDp,
                    minimal,
                    workspace != null || multiSelectDeleteMode || transcriptRequest != null || wave2.splitState.activePane != null,
                )
            var adjacentRequest by remember(navigation, session) { mutableStateOf<Pair<NavigationOrigin, Int>?>(null) }
            val needsDrawerCounts =
                !minimal &&
                    (
                        !compactChat ||
                            workspace != null ||
                            drawer.isOpen ||
                            drawer.targetValue == DrawerValue.Open ||
                            adjacentRequest != null
                    )
            val feed =
                if (widget || showFeed || needsDrawerCounts) {
                    rememberMessageFeed(
                        state,
                        groups,
                        transcripts,
                        organization,
                        markers,
                        resultAccess.resultEntries,
                        cloudArchivedItems,
                        ::canDisplayProfile,
                        ::canListSessions,
                        taskAccess::sessionHidden,
                        openLocal,
                        openDirect,
                        openRoom,
                        pendingApprovalSessionKeys,
                        runningQualifiedIds,
                        forkLinks = forkLinks,
                        identityIndex = archivedIndex,
                    )
                } else {
                    emptyList()
                }
            val totals =
                if (widget || showFeed || needsDrawerCounts) {
                    inboxUnread(feed, markers, resultAccess.resultEntries)
                } else {
                    UnreadSnapshot()
                }
            SideEffect {
                resultAccess.unreadAccess.update(feed, totals)
                resultAccess.reads.total = totals
            }
            val currentInbox by rememberUpdatedState(inboxItems)
            val currentFeed by rememberUpdatedState(feed)

            fun chatOwnsKeyboard(): Boolean =
                state.logged &&
                    state.authGeneration == uiAuth &&
                    state.current === session &&
                    navigation.page == HomePage.Chat &&
                    workspace == null &&
                    navigation.overlay == null &&
                    !parity.commandPaletteController.visible &&
                    parity.review == null &&
                    parity.stopRequest == null &&
                    !hasPendingReview() &&
                    parity.errorRecoveryController.activeReport == null &&
                    !drawer.isOpen &&
                    drawer.targetValue == DrawerValue.Closed &&
                    !multiSelectDeleteMode &&
                    !scheduleNavigation.sidePanelOpen &&
                    inboxState.requestedPrompt == null

            LaunchedEffect(adjacentRequest) {
                val (origin, direction) = adjacentRequest ?: return@LaunchedEffect
                adjacentRequest = null
                if (minimal || !chatOwnsKeyboard() || !navigation.isCurrentOrigin(origin, state.current)) return@LaunchedEffect
                val target = currentFeed.adjacentConversation(session, direction)
                if (target == null) {
                    state.hint = "没有相邻的对话，可在最近对话中选择"
                } else {
                    saveReadingPositionNow(session)
                    openMessage(target)
                }
            }

            fun activityAvailable() =
                taskAccess.active &&
                    state.authGeneration == uiAuth &&
                    profiles.directoryVerified &&
                    !profiles.directoryDenied &&
                    (navigation.workspace as? HermesWorkspace.Directory)?.tab == HomeTab.Activity &&
                    navigation.overlay == null &&
                    parity.review == null &&
                    parity.stopRequest == null &&
                    inboxState.openResult == null &&
                    !parity.commandPaletteController.visible

            fun handoffAccountReady() =
                dashboardAccount != null &&
                    dashboardAccount.api === api &&
                    activity.dashboard.account === dashboardAccount &&
                    state.authGeneration == uiAuth &&
                    state.queueRestoreReady &&
                    taskAccess.active &&
                    profiles.directoryVerified &&
                    !profiles.directoryDenied

            fun canShowHandoff(profile: String) = canChat(profile) && canListSessions(profile) && taskAccess.owner(profile) != null

            fun handoffPrivateChat(): Boolean {
                val currentComposer = session === state.composer && navigation.page == HomePage.Chat && workspace == null
                return state.current === session &&
                    currentRoom == null &&
                    session.canHostForegroundHandoff(currentComposer) &&
                    canEditTarget(session)
            }

            fun recoverHandoff(
                item: ForegroundHandoffItem,
                failure: ForegroundHandoffRetry,
                visible: () -> Boolean,
            ): HandoffRecovery {
                val profile = item.subject.botProfile
                val recovery =
                    failure.recovery {
                        taskAccess.owner(profile)?.let { owner ->
                            parity.openForBot(ParityRoute.MobileGrants, owner, RouteFocus.MobileReceipt(item.subject, item.sessionEpoch))
                        }
                    }
                return recovery.guarded {
                    val account = dashboardAccount ?: return@guarded false
                    visible() &&
                        handoffAccountReady() &&
                        activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                        resultCoordinator.resultLock.unlocked() &&
                        mobileActions?.current == null &&
                        session.botProfile == profile &&
                        handoffPrivateChat() &&
                        canShowHandoff(profile) &&
                        item == readForegroundHandoff(ctx, account, profile, parity.mobileGrantStore, parity.mobileCoordinator)
                }
            }

            val mobileHandoffs =
                rememberForegroundHandoffs(
                    dashboardAccount,
                    if (foreground == Lifecycle.State.RESUMED && handoffAccountReady()) verifiedRoutes else emptyList(),
                    ::canShowHandoff,
                    parity.mobileGrantStore,
                    parity.mobileCoordinator,
                    resultCoordinator.resultLock,
                )
            val handoffCoordinator =
                rememberRootForegroundHandoffCoordinator(
                    context = ctx,
                    scope = scope,
                    lifecycleState = { activity.lifecycle.currentState },
                    dashboardAccount = dashboardAccount,
                    state = state,
                    navigation = navigation,
                    scheduleNavigation = scheduleNavigation,
                    parity = parity,
                    wave2 = wave2,
                    drawer = drawer,
                    inboxState = inboxState,
                    resultLock = resultCoordinator.resultLock,
                    session = session,
                    workspace = workspace,
                    minimal = minimal,
                    uiAuth = uiAuth,
                    multiSelectDeleteMode = multiSelectDeleteMode,
                    currentFeed = currentFeed,
                    handoffAccountReady = ::handoffAccountReady,
                    handoffPrivateChat = ::handoffPrivateChat,
                    canShowHandoff = ::canShowHandoff,
                    canChangeTab = ::canChangeTab,
                    hasPendingReview = ::hasPendingReview,
                    saveReadingPositionNow = ::saveReadingPositionNow,
                    openBotDraft = { target, auth -> openBotDraft(target, auth) },
                    leaveFork = forkAction::leave,
                    revealDestinationChat = ::revealDestinationChat,
                )

            BindMobileHandoffNotifications(
                activity,
                dashboardAccount,
                state,
                inboxState.noticeOpenings,
                ready = { profiles.directoryVerified && !profiles.directoryDenied && state.queueRestoreReady },
                onOpen = handoffCoordinator::open,
            )

            fun previewTask(
                target: InboxTarget,
                run: MessageFeedRow? = null,
            ) {
                fun current() =
                    activityAvailable() &&
                        if (run == null) {
                            currentInbox.findExactTarget(target)?.target?.matches(target) == true
                        } else {
                            currentFeed.currentActivityRun(run) != null
                        }
                if (hasPendingReview() || !current()) return
                if (target is InboxTarget.Prompt) {
                    val thread = taskAccess.resolve(target.location, sameTurn = true) ?: return
                    val live = thread.pendingInboxTurn(taskAccess::sessionHidden, ::canListSessions) ?: return
                    if (live.startedAt == target.startedAt &&
                        live.promptParts.any { it === target.prompt && it.pendingQuestionOrApproval() }
                    ) {
                        resultCoordinator.reviewPrompt(target, thread)
                    }
                    return
                }
                activityPreview =
                    workspaceTaskPreview(
                        target,
                        run != null,
                        navigation,
                        state,
                        taskAccess,
                        groups,
                        transcripts,
                        ::current,
                    ) enter@{ source ->
                        if (!current() || !scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) return@enter
                        when (source) {
                            is InboxTarget.Directory -> {
                                openDirect(source.entry)
                                if (run == null && entryMatchesCurrent(source.entry)) {
                                    inboxState.requestPrompt(InboxTarget.Prompt(state.currentKey))
                                }
                            }
                            is InboxTarget.Group -> {
                                openRoom(source.room)
                                if (run == null && state.current.hostedRoomKey == source.room.key) inboxState.requestGroupAction(source)
                            }
                            is InboxTarget.Prompt -> Unit
                        }
                    }
            }

            fun previewRun(row: MessageFeedRow) {
                if (hasPendingReview() || !activityAvailable()) return
                val selected = currentFeed.currentActivityRun(row) ?: return
                val item = resultAccess.taskSnapshot.items.singleOrNull { it.source.matchesRow(selected) }
                if (item != null && (item.source.location != null || item.canStop)) {
                    resultCoordinator.reviewTask(item)
                } else {
                    val target = selected.activityTarget(taskAccess)
                    if (target != null) previewTask(target, selected) else state.hint = "任务状态已变化。请刷新动态。"
                }
            }

            var refreshingDirectory by remember(uiAuth, profiles) { mutableStateOf(false) }
            directoryContent = { tab ->
                WorkspaceDirectory(
                    tab = tab,
                    instance = currentInstanceName,
                    services = api.services,
                    profiles = profiles,
                    directory = state.directory,
                    inbox = inboxItems,
                    mobileHandoffs = mobileHandoffs,
                    onOpenMobileHandoff = {
                        if (activityAvailable()) handoffCoordinator.navigate(it.subject, it.sessionEpoch, it)
                    },
                    running = feed.filter { it.activeTurn && it.summary.status != MessageStatus.Waiting },
                    results = resultAccess.resultEntries,
                    deliveries = countRoutinesInboxUnread(sprint.routinesSnapshots, verifiedRoutes.toSet()),
                    artifacts = accountLibrary.visible,
                    bots = botFilterOptions,
                    onSearch = { parity.commandPaletteController.open() },
                    onOpenModule = parity::openRoute,
                    onOpenResult = resultCoordinator::showResultDetails,
                    onOpenPrompt = { previewTask(it) },
                    onOpenRun = ::previewRun,
                    onPreviewPrompt = { previewTask(it.target) },
                    onPreviewRun = ::previewRun,
                    onOpenSchedule = { owner ->
                        if (state.logged && state.authGeneration == uiAuth && owner in verifiedRoutes && canDisplayProfile(owner)) {
                            navigation.showDetail(HermesWorkspace.Schedule(sourceProfile = owner))
                        }
                    },
                    onOpenLibrary = { artifact ->
                        if (state.logged && state.authGeneration == uiAuth && (artifact == null || accountLibrary.canRead(artifact))) {
                            navigation.showDetail(HermesWorkspace.Library(artifact?.profile, artifact?.id))
                        }
                    },
                    onOpenProjects = navigation::openProjects,
                    checkingProfiles = refreshingDirectory,
                    onRetryDirectory = {
                        if (state.logged &&
                            state.authGeneration == uiAuth &&
                            !refreshingDirectory &&
                            !profiles.directoryDenied &&
                            api.services.shouldCheck(api.services.rest("/api/profiles"), manual = true) &&
                            api.services.shouldCheck(api.services.rest("/api/profiles/active"), manual = true)
                        ) {
                            if (profiles.directoryVerified && profiles.directoryError.isBlank()) {
                                directoryPolling.pull()
                            } else {
                                refreshingDirectory = true
                                scope.launch {
                                    try {
                                        profiles.refreshDirectory()
                                        if (state.logged && state.authGeneration == uiAuth && profiles.directoryVerified) {
                                            directoryPolling.pull()
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        if (failure is ApiException && failure.httpCode == 401) handle401(uiAuth)
                                    } finally {
                                        refreshingDirectory = false
                                    }
                                }
                            }
                        }
                    },
                    onBack = navigation::closeWorkspace,
                )
            }
            if (widget) {
                WorkspaceWidgetBridge(
                    activity = activity,
                    account = dashboardAccount,
                    ready = profiles.directoryVerified,
                    denied = profiles.directoryDenied || profiles.loginExpired,
                    preferred = nextRoute(),
                    bots = botFilterOptions.filter { canChat(it.profile) },
                    rows = feed,
                    inbox = inboxItems,
                    minimal = minimal,
                    unread = if (minimal) null else totals.count,
                    canOpen = { scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane() },
                    onMessages = {
                        backToMessages()
                        navigateTab(HomeTab.Conversations)
                    },
                    onNewChat = { openBotDraft(it, uiAuth) },
                    onOpen = ::openMessage,
                )
            }
            val conversations =
                HomeConversationActions(
                    reads = resultAccess.reads,
                    open = ::openMessage,
                    stop = { target, turn ->
                        if (target.canRequestStop(turn) &&
                            !isSessionDenied(target) &&
                            canDisplayProfile(target.botProfile)
                        ) {
                            stop(target, turn)
                        }
                    },
                    settings = { room ->
                        if (room.created && groups.canReadRoom(room) && canDisplayProfile(room.profile)) {
                            pendingManageRoom = room.key
                            openRoom(room)
                        }
                    },
                    chooseBranch = { row ->
                        openMessage(row)
                        if (navigation.page == HomePage.Chat) state.hint = "选择一条回复，再点「创建分支」"
                    },
                    onVisible = { directoryOwner.updateVisibleSessions(it) },
                )
            if (showFeed) {
                var fetchingRooms by remember(groups, uiAuth) { mutableStateOf(false) }
                // Expiration must not replace a row under the user's finger with an unrelated Bot's conversation.
                val historyScope = handoffCoordinator.history?.takeIf { navigation.page == HomePage.History }
                val historyFilter =
                    historyScope?.let { target ->
                        mobileHandoffs.firstOrNull { it.subject.matches(target.subject) && it.sessionEpoch == target.sessionEpoch }
                    }
                val filterVisible =
                    historyScope != null &&
                        (historyFilter != null || rememberHandoffVisibility(resultCoordinator.resultLock))
                val filterAllowed =
                    historyScope != null && filterVisible && handoffAccountReady() && canShowHandoff(historyScope.subject.botProfile)
                val visibleRows =
                    when {
                        historyScope == null -> feed
                        filterAllowed -> historyScope.privateRows(feed)
                        else -> emptyList()
                    }
                val home =
                    MessageHomeActions(
                        fetchingRooms = fetchingRooms,
                        newPrivate = { openBotDraft(it, uiAuth) },
                        newGroup = { room ->
                            if (profiles.directoryVerified &&
                                room.profile in profiles.directory?.profiles.orEmpty() &&
                                (room.created && groups.canReadRoom(room) || !room.created && groups.canCreateAsHost(room.profile))
                            ) {
                                groups.bind(room.key, room)
                                openGroup(room)
                                revealDestinationChat()
                            }
                        },
                        newStage = { host, proposal ->
                            showMeeting(WorkgroupOrigin("inbox:" + java.util.UUID.randomUUID(), host), proposal)
                        },
                        refresh = {
                            wave2.refreshServerHealth(activity.dashboard.servers, uiAuth, force = true)
                            directoryPolling.pull()
                            if (!fetchingRooms && verifiedRoutes.isNotEmpty()) {
                                fetchingRooms = true
                                scope.launch {
                                    try {
                                        for (host in verifiedRoutes) {
                                            if (!state.logged || state.authGeneration != uiAuth) break
                                            if (!canDisplayProfile(host)) continue
                                            try {
                                                groups.refreshRooms(host)
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (failure: Exception) {
                                                // Other profiles can still refresh. The room store handles revoked access.
                                                if (failure is ApiException && failure.httpCode == 401) {
                                                    handle401(uiAuth)
                                                    break
                                                }
                                            }
                                        }
                                    } finally {
                                        fetchingRooms = false
                                    }
                                }
                            }
                            if (!profiles.directoryVerified || profiles.directoryError.isNotBlank()) {
                                scope.launch {
                                    try {
                                        profiles.refresh(nextRoute())
                                        if (state.authGeneration == uiAuth) directoryPolling.pull()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        if (failure is ApiException && failure.httpCode == 401) handle401(uiAuth)
                                    }
                                }
                            }
                        },
                        loadArchived = {
                            if (state.directory.error != null || !state.directory.hasResult) directoryPolling.pull()
                        },
                        settings = { workspace = HermesWorkspace.Settings(nextRoute()) },
                        partners = {
                            navigateTab(HomeTab.Management)
                            if (workspace is HermesWorkspace.Settings) navigation.managementPage.value = "bots"
                        },
                        directory = parity::openDirectory,
                        sites = switcher,
                        pending = pendingGroupBanner,
                        recheck = {
                            RootConversationRecheckHost(
                                state = state,
                                api = api,
                                profiles = profiles,
                                accountKey = accountKey,
                                sprint = sprint,
                                personalAccess = personalAccess,
                                persistence = persistence,
                                directoryOwner = directoryOwner,
                                canListSessions = ::canListSessions,
                                onUnauthorized = ::handle401,
                                onOpenTarget = { target ->
                                    openLocalEntry(
                                        ConversationReads.Entry(target, localSnapshot(target)),
                                    )
                                },
                            )
                            if (workspace == null && historyScope != null && historyFilter == null) {
                                if (filterVisible) {
                                    HandoffHistoryFilter(if (filterAllowed) historyScope.botLabel(botFilterOptions) else null) {
                                        handoffCoordinator.clearHistory()
                                    }
                                }
                            } else if (workspace == null) {
                                for (item in listOfNotNull(historyFilter).ifEmpty { mobileHandoffs }) {
                                    ForegroundHandoffBanner(
                                        item,
                                        item.botLabel(botFilterOptions),
                                        historyFilter = historyFilter != null,
                                        openDraft =
                                            if (historyFilter != null && visibleRows.isEmpty()) {
                                                { handoffCoordinator.navigate(item.subject, item.sessionEpoch, item, openDraft = true) }
                                            } else {
                                                null
                                            },
                                    ) {
                                        if (historyFilter != null) {
                                            handoffCoordinator.clearHistory()
                                        } else {
                                            handoffCoordinator.navigate(item.subject, item.sessionEpoch, item)
                                        }
                                    }
                                }
                            }
                        },
                    )
                val route = navigation.page
                val pageKey = if (historyScope != null) "handoff:${historyScope.subject.storageKey()}" else "home:$accountKey:${route.name}"
                if (historyScope != null || route == HomePage.CreateBot || route == HomePage.CreateGroup || route == HomePage.Templates) {
                    DisposableEffect(pageKey) { onDispose { homeState.removeState(pageKey) } }
                }
                homeState.SaveableStateProvider(pageKey) {
                    MobileHome(
                        navigation,
                        usageMode,
                        state,
                        groups,
                        profiles,
                        botPreferences,
                        botCreator,
                        groupPresets,
                        organization,
                        markers,
                        visibleRows,
                        sidebarMutations,
                        conversations,
                        home,
                        covered = workspace != null,
                        peerCoordinator = groupPeers,
                        onBackFromArchive = {
                            val destination = navigation.returnToSettings()
                            if (destination == null) navigation.page = HomePage.Messages else workspace = destination
                        },
                        catalog = catalog,
                        gateway = api.nativeGateway,
                        onUnauthorized = { handle401(uiAuth) },
                        creationModels = ::creationModels,
                        search = {
                            MessageSearchScreen(
                                profiles,
                                feed,
                                localSearch,
                                accountLibrary.visible,
                                workspaces,
                                MessageSearchActions(
                                    conversation = ::openMessage,
                                    bot = { profile ->
                                        if (canDisplayProfile(profile)) workspace = HermesWorkspace.Settings(profile, openBot = true)
                                    },
                                    attachment = { item ->
                                        val detail = accountLibrary.detailFor(item, taskAccess)
                                        if (detail != null) {
                                            workspace = detail
                                        } else {
                                            Toast.makeText(ctx, "成果或访问权限已变化。请重新选择。", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    scheduled = { owner, id ->
                                        if (canDisplayProfile(owner) && !workspaces.forProfile(owner).cannotReadJob(id)) {
                                            workspace = HermesWorkspace.Schedule(sourceProfile = owner, taskId = id)
                                        }
                                    },
                                    local = searchHost::openSearchResult,
                                    remote = searchHost::openRemoteSearchResult,
                                    search = searchHost.sessionQuery,
                                    canListSessions = ::canListSessions,
                                    denied = taskAccess::sessionHidden,
                                ),
                                initialSearch = searchState.requestedHistorySearch,
                                onInitialSearch = searchState::consumeHistorySearch,
                                onBack = {
                                    val prior = searchState.takeHistorySearchOrigin()
                                    if (prior != null && taskAccess.active && prior.host === navigation) {
                                        navigation.page = prior.page
                                        workspace = prior.workspace
                                        navigation.managementPage.value = prior.managementPage
                                        parity.commandPaletteController.resumeResults()
                                    } else {
                                        navigation.page = HomePage.Messages
                                    }
                                },
                                earlierMessageSearch = searchHost.earlierMessageSearchHost,
                            )
                        },
                        projects = {
                            MobileProjectsScreen(
                                api.nativeGateway,
                                profiles,
                                catalog,
                                feed,
                                access = projectAccess,
                                onStart = { opening ->
                                    val owner = opening.project.profile
                                    if (state.logged &&
                                        state.authGeneration == uiAuth &&
                                        canChat(owner) &&
                                        canListSessions(owner) &&
                                        !sprint.isDirectoryDenied(owner) &&
                                        opening.authentication == api.nativeGateway.authenticationGeneration &&
                                        opening.grant == runCatching { profiles.profileGrant(owner) }.getOrNull()
                                    ) {
                                        state.openProjectDraft(opening)
                                        revealDestinationChat()
                                    } else {
                                        state.hint = "此 Bot 暂时不可对话，请刷新名单"
                                    }
                                },
                                onOpen = { row, project ->
                                    openMessage(row)
                                    val opened = state.current
                                    val id = opened.historySessionId
                                    if (navigation.page == HomePage.Chat &&
                                        opened.botProfile == project.profile &&
                                        id != null &&
                                        profileSessionKey(project.profile, id) in row.item.sessionIds
                                    ) {
                                        opened.referenceTarget =
                                            if (project.kind == ProjectKind.Saved && !project.archived) {
                                                ReferenceTarget(project.profile, project.id, id)
                                            } else {
                                                null
                                            }
                                    }
                                },
                                onUnauthorized = { handle401(uiAuth) },
                                directed = requestedProject,
                                onDirected = { request, accepted ->
                                    if (requestedProject === request) {
                                        requestedProject = null
                                        if (!accepted) state.hint = "项目已变化。请重新搜索。"
                                    }
                                },
                                onBack = navigation::closeProjects,
                            )
                        },
                    )
                }
            } else if (minimalBlocked) {
                HiddenDestination(
                    back = { navigation.page = HomePage.History },
                    standard = { changeMode(UsageMode.Standard, keepDestination = true) },
                )
            } else {
                val sidebarProjectItems =
                    remember(catalog.entries, profiles.summaries) {
                        catalog.entries.map { listing ->
                            val proj = listing.project
                            val botLabel = profiles.summaries[proj.profile]?.label?.takeIf(String::isNotBlank) ?: proj.profile
                            val qualifiedIds =
                                listing.previewIds.mapTo(mutableSetOf()) { raw ->
                                    if (':' in raw) raw else profileSessionKey(proj.profile, raw)
                                }
                            SidebarProjectItem(
                                key = "${proj.profile}:${proj.id}",
                                id = proj.id,
                                name = proj.name,
                                profile = proj.profile,
                                botLabel = botLabel,
                                subtitle = proj.directories.firstOrNull() ?: proj.description.takeIf(String::isNotBlank),
                                kind = proj.kind,
                                sessionCount = listing.count,
                                sessionIds = qualifiedIds,
                                onOpenProject = {
                                    val owner = taskAccess.owner(proj.profile)
                                    if (owner != null) {
                                        requestedProject = DirectedProject(owner, listing)
                                    }
                                    navigation.openProjects()
                                },
                            )
                        }
                    }
                SessionDrawer(
                    scheduleNavigation = scheduleNavigation,
                    projectItems = sidebarProjectItems,
                    projectsLoading = catalog.loading,
                    projectsError = catalog.failures.takeIf { it > 0 }?.let { "部分项目暂时无法加载" },
                    onRefreshProjects = catalog::refresh,
                    onManageProjects = navigation::openProjects,
                    recentList =
                        if (wideRecents) {
                            {
                                homeState.SaveableStateProvider("recents:$accountKey") {
                                    ConversationPane(
                                        profiles = profiles,
                                        organization = organization,
                                        markers = markers,
                                        mutations = sidebarMutations,
                                        actions = conversations,
                                        rows = feed,
                                        active = drawer.isClosed && navigation.overlay == null,
                                        onNew = ::newChat,
                                        showAll = { navigateTab(HomeTab.Conversations) },
                                    )
                                }
                            }
                        } else {
                            null
                        },
                    destinations =
                        DrawerDestinations(
                            total = totals,
                            rows = feed.associate { row -> row.key to row.unreadSnapshot(markers.marked(row.key)) },
                            prepareMark = resultAccess.reads::prepareMark,
                            select = ::navigateTab,
                            minimal = minimal,
                            onOpenProjects = navigation::openProjects,
                            onOpenSchedule = {
                                val scheduleOwner = primaryBot ?: verifiedRoutes.firstOrNull()
                                if (scheduleOwner != null) {
                                    navigation.showDetail(HermesWorkspace.Schedule(sourceProfile = scheduleOwner))
                                } else {
                                    navigateTab(HomeTab.Activity)
                                }
                            },
                            onOpenKanban = {
                                val kanbanOwner = primaryBot?.let(taskAccess::owner)
                                if (kanbanOwner != null) {
                                    parity.openForBot(ParityRoute.Kanban, kanbanOwner)
                                } else {
                                    navigateTab(HomeTab.Activity)
                                }
                            },
                            pendingActivityCount =
                                inboxItems.size +
                                    resultCoordinator.drawerCounts.unreadResultCount +
                                    mobileHandoffs.sumOf { it.count },
                        ),
                    minimalHistory =
                        if (minimal) {
                            { navigation.page = HomePage.History }
                        } else {
                            null
                        },
                    palette = p,
                    state = state,
                    onLocal = openLocal,
                    onRemote = openDirect,
                    onNewChat = ::newChat,
                    onRefresh = {
                        directoryPolling.pull()
                        wave2.refreshServerHealth(activity.dashboard.servers, uiAuth, force = true)
                    },
                    onOpenChanged = { open ->
                        if (open) {
                            forkAction.leave()
                            wave2.refreshServerHealth(activity.dashboard.servers, uiAuth)
                        } else {
                            leaveSelection()
                        }
                        directoryPolling.drawer(open)
                    },
                    onVisibleSessionsChanged = { directoryOwner.updateVisibleSessions(it) },
                    coveredByWorkspace = workspace is HermesWorkspace.SidebarPage,
                    drawer = drawer,
                    localSearch = localSearch,
                    onSearchHit = searchHost::openSearchResult,
                    organization = organization,
                    shelfVisible = resultCoordinator::shelfVisible,
                    canDisplayProfile = ::canListSessions,
                    drawerCounts = resultCoordinator.drawerCounts,
                    onOpenResults = { inboxState.openResultsHistory() },
                    onOpenBranchesLibrary =
                        if (canDisplayProfile(libraryRoute)) {
                            { workspace = HermesWorkspace.Plans(ParallelRoute.Library, libraryRoute) }
                        } else {
                            null
                        },
                    serverName = currentInstanceName,
                    serverHealth = wave2.serverHealthByOrigin[currentServerOriginKey],
                    currentServerOriginKey = currentServerOriginKey,
                    serverHealthCheck = wave2.serverChecksByOrigin[currentServerOriginKey] ?: ServerCheck(),
                    savedServers = savedSidebarServers,
                    onQuickSwitchServer = switcher.select,
                    onOpenServerSettings = switcher.manage,
                    multiSelectDeleteMode = multiSelectDeleteMode,
                    onExitMultiSelectDelete = ::leaveSelection,
                    onBulkDeleteSessions = { selectedItems, closed ->
                        SessionBatchScreen(batchAccess, fromDrawer = selectedItems, onClose = closed)
                    },
                    pendingApprovalSessionKeys = pendingApprovalSessionKeys,
                    botFilterOptions = botFilterOptions,
                    selectedBotFilter = selectedBotFilter,
                    onSelectBotFilter = { selectedBotFilter = it },
                    supportsExternalChannelsToggle = verifiedRoutes.isNotEmpty(),
                    includeExternalChannels = includeExternalChannels,
                    onToggleExternalChannels = { enabled ->
                        includeExternalChannels = enabled
                    },
                    remoteSearch = searchHost.sessionQuery,
                    earlierMessageSearch = searchHost.earlierMessageSearchHost,
                    isOffline = !networkOnline || networkRestricted,
                    onRemoteSearchHit = searchHost::openRemoteSearchResult,
                    supportsCloudArchive = verifiedRoutes.isNotEmpty(),
                    cloudArchivedItems = cloudArchivedItems,
                    identityIndex = archivedIndex,
                    denied = taskAccess::sessionHidden,
                    cloudArchivedLoading = state.directory.loading,
                    onLoadArchivedSessions = {
                        if (state.directory.error != null || !state.directory.hasResult) directoryPolling.pull()
                    },
                    mutations = sidebarMutations,
                    forkLinks = forkLinks,
                    extraItems =
                        groups.rooms.filter { canDisplayProfile(it.profile) && groups.canReadRoom(it) }.map { room ->
                            val groupStatus =
                                if (room.needsAction) SessionDisplayStatus.NeedsConfirmation else SessionDisplayStatus.Idle
                            SessionSidebarItem(
                                key = room.key,
                                title = room.name,
                                status = if (room.needsAction) SessionDisplayStatus.NeedsConfirmation.label else "群聊",
                                selected = currentRoom?.key == room.key,
                                lastActiveAt = room.updatedAt,
                                onSelect = { openRoom(room) },
                                nonHistoryTarget =
                                    groups.captureRoomRead(room).let { read ->
                                        SidebarNonHistoryTarget.group(room) { read() && canDisplayProfile(room.profile) }
                                    },
                                profileName = room.profile,
                                displayStatus = groupStatus,
                            )
                        },
                    externalSelection = currentRoom?.created == true,
                    footer = { open, close ->
                        BotProfileFooter(profiles, nextProfile, open, onSelect = {
                            botPreferences.select(it)
                            nextProfile = it
                            state.nextBot = nextRoute()
                            if (state.current === state.composer) {
                                state.newChatFor(nextRoute(), bindInitial = groups.roomForDraft(state.composer.composerSlot) == null)
                            }
                            close()
                        }, onOpenSettings = {
                            close()
                            workspace = HermesWorkspace.Settings(nextProfile ?: primaryBot)
                        })
                    },
                ) { openSidebar ->
                    val keyboardOwner = taskAccess.locate(session)
                    val shortcutLocale by rememberUpdatedState(LocalHermesLocale.current)
                    val parityShortcutAuthBots =
                        verifiedRoutes.map { prof ->
                            val label = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                            prof to label
                        }
                    BoxWithConstraints(
                        Modifier
                            .fillMaxSize()
                            .systemBarsPadding()
                            .imePadding()
                            .hermesExternalKeyboardShortcuts(
                                onAction = { action ->
                                    if (action == ExternalShortcutAction.SendMessage) return@hermesExternalKeyboardShortcuts false
                                    if (hasPendingReview() || session.composerEditor.composition != null) {
                                        return@hermesExternalKeyboardShortcuts false
                                    }
                                    if (action == ExternalShortcutAction.DismissOrStop && drawer.isOpen) {
                                        scope.launch { drawer.close() }
                                        return@hermesExternalKeyboardShortcuts true
                                    }
                                    if (!chatOwnsKeyboard() &&
                                        action != ExternalShortcutAction.DismissOrStop &&
                                        !(action == ExternalShortcutAction.ToggleSidebar && drawer.isOpen)
                                    ) {
                                        return@hermesExternalKeyboardShortcuts false
                                    }
                                    val source = navigation.captureOrigin(session)
                                    val selectedBot =
                                        (action as? ExternalShortcutAction.SwitchBotIndex)?.let {
                                            parityShortcutAuthBots.getOrNull(it.index)?.first?.let(taskAccess::owner)
                                        }

                                    fun ready(): Boolean {
                                        val issue =
                                            action.shortcutIssue(
                                                selectedBot,
                                                profiles.directory?.profiles.orEmpty(),
                                                { profile -> if (profiles.canStartChat(profile)) taskAccess.owner(profile) else null },
                                            ) {
                                                transcriptTarget?.canOpen(state.current, transcriptRequest) == true
                                            }
                                        if (issue == null) return true
                                        state.hint = activity.forHermesLocale(shortcutLocale).resources.getString(issue)
                                        return false
                                    }
                                    if (!ready()) return@hermesExternalKeyboardShortcuts true

                                    fun performAction(): Boolean =
                                        handleParityExternalShortcut(
                                            action = action,
                                            parity = parity,
                                            authorizedBots = parityShortcutAuthBots,
                                            onRequestStop = {
                                                if (chatOwnsKeyboard() && session.live?.finished == false) {
                                                    parity.chooseStop(session, taskAccess.locate(session))
                                                }
                                            },
                                            onNewChat = ::newChat,
                                            onOpenSettings = { navigateTab(HomeTab.Management) },
                                            onToggleSidebar = {
                                                if (drawer.isOpen) scope.launch { drawer.close() } else openSidebar()
                                            },
                                            onSelectBot = { target ->
                                                if (selectedBot != null &&
                                                    selectedBot.profile == target &&
                                                    taskAccess.retains(selectedBot)
                                                ) {
                                                    openBotDraft(target, uiAuth)
                                                } else {
                                                    state.hint =
                                                        activity
                                                            .forHermesLocale(shortcutLocale)
                                                            .resources
                                                            .getString(R.string.parity_start_unavailable)
                                                }
                                            },
                                            onTranscriptTool = ::openTranscriptTool,
                                            onAdjacent = { adjacentRequest = navigation.captureOrigin(session) to it },
                                        )
                                    if (minimal && action.requiresStandardMode) {
                                        inStandardMode(action::shortcutTitle, source, ::ready) { performAction() }
                                        true
                                    } else {
                                        performAction()
                                    }
                                },
                            ),
                    ) {
                        val chatHeight = maxHeight
                        val splitCompactHeight = isShortLandscapeWindow(chatHeight.value)
                        val splitWindowAllowed = !minimal && canShowSplitMode(maxWidth.value)
                        val isSessionAuthorityActive =
                            activeChatProfile != null &&
                                canChat(activeChatProfile) &&
                                isPrivateAuthorityContract(chatContracts[activeChatProfile])
                        LaunchedEffect(uiAuth, activeChatProfile, isSessionAuthorityActive) {
                            wave2.probeWorkspaceCapabilities(
                                profile = activeChatProfile,
                                authGen = uiAuth,
                                isSessionAuthority = isSessionAuthorityActive,
                                onUnauthorized = ::handle401,
                            )
                        }
                        val availableSplitPanes =
                            wave2.availableSplitPanes(
                                subagentAvailable =
                                    currentRoom == null &&
                                        showVerifiedHistory &&
                                        !session.previewUnavailable &&
                                        (
                                            isSessionAuthorityActive ||
                                                session.retainedSubagents.isNotEmpty() ||
                                                session.displayHistory.any { msg ->
                                                    msg.parts.any { it is Part.Subagent || it is Part.DelegationNotice } ||
                                                        msg.role == "user" &&
                                                        msg.plainText.hasDelegationBatchHeader()
                                                }
                                        ),
                                profile = activeChatProfile,
                                authGen = uiAuth,
                                isSessionAuthority = isSessionAuthorityActive,
                            )
                        LaunchedEffect(availableSplitPanes) {
                            val currentPane = wave2.splitState.activePane
                            if (currentPane != null && currentPane !in availableSplitPanes) {
                                val fallback = orderedAvailableSplitPanes(availableSplitPanes).firstOrNull()
                                if (fallback != null) {
                                    wave2.selectSplitPane(fallback, availableSplitPanes)
                                } else {
                                    wave2.closeSplit()
                                }
                            }
                        }
                        val authorizedBotPairs =
                            verifiedRoutes.map { prof ->
                                val label = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                                prof to label
                            }
                        val hostedGroupCronTargets =
                            groups.rooms
                                .filter { it.created && canDisplayProfile(it.profile) && groups.canReadRoom(it) }
                                .map { room ->
                                    CronRoomDeliveryOption(
                                        roomId = room.id,
                                        hostProfile = room.profile,
                                        roomName = room.name,
                                    )
                                }
                        val authorizedCronRoomWires = hostedGroupCronTargets.mapTo(mutableSetOf()) { it.wireTarget }
                        val splitSubagentRoster =
                            activeChatProfile
                                ?.let(sprint.subagentRosters::get)
                                .orEmpty()
                                .filter {
                                    it.sessionId in
                                        setOfNotNull(
                                            session.sessionId,
                                            session.historySessionId,
                                            session.storedSessionId,
                                        )
                                }.filterNot { item ->
                                    taskAccess.sessionHidden(activeChatProfile, item.sessionId) ||
                                        taskAccess.sessionHidden(activeChatProfile, item.subagentId)
                                }
                        val splitWorktrees = sprint.worktrees[session.key].orEmpty()
                        val canInviteGroup = session === state.composer && currentRoom?.created != true && !session.groupSending
                        val canViewGroup = currentRoom?.created == true
                        val openInviteGroup: () -> Unit = {
                            showMeeting(
                                WorkgroupOrigin(
                                    "manual:$currentRoomSlot",
                                    roomProfile,
                                    excerpt = session.input,
                                    localFiles = session.draftAttachments,
                                ),
                                null,
                            )
                        }
                        val currentGroupManage =
                            currentRoom
                                ?.takeIf {
                                    it.created &&
                                        it.members.isNotEmpty() &&
                                        canDisplayProfile(it.profile) &&
                                        groups.canReadRoom(it)
                                }?.let { groups.manageCapabilities(it) }
                                ?: HostedGroupManageCapabilities()
                        val currentGroupWorking = currentRoom?.let { groups.history(it).working } == true
                        val destination =
                            if (currentRoom == null &&
                                toolsEditable &&
                                session.botProfile in verifiedRoutes &&
                                chatContracts[session.botProfile] != NativeChatContract.PlainDesktop
                            ) {
                                session.referenceDestination(state.directory)
                            } else {
                                null
                            }
                        val referenceControls =
                            remember(
                                referenceAccess,
                                session,
                                destination,
                                uiAuth,
                                minimal,
                                session.historyEpoch,
                                session.accessRevision,
                                session.botProfile?.let(taskAccess::owner),
                            ) {
                                val binding = TimelineLocation(session.key, null).boundTo(session)
                                val authority = taskAccess.locate(session)
                                ConversationReferences(
                                    session,
                                    destination,
                                    referenceAccess,
                                    current = {
                                        state.logged &&
                                            state.authGeneration == uiAuth &&
                                            navigation.page == HomePage.Chat &&
                                            workspace == null &&
                                            state.current === session &&
                                            binding.belongsTo(session) &&
                                            taskAccess.resolve(authority) === session &&
                                            canEditTarget(session) &&
                                            (destination == null || session.referenceDestination(state.directory) == destination)
                                    },
                                    unauthorized = { handle401(uiAuth) },
                                    openSource = { owner, id ->
                                        if (canDisplayProfile(owner) && !taskAccess.sessionHidden(owner, id)) {
                                            openWorkspaceSession(id, profile = owner)
                                        }
                                    },
                                )
                            }
                        if (!minimal) ReferenceDialogs(referenceControls, referenceAccess)
                        val collaboration = if (!minimal && currentRoom == null && toolsEditable) taskAccess.locate(session) else null
                        val structuredActions =
                            buildConversationActions(
                                transcriptAvailable = transcriptTarget != null,
                                editable = toolsEditable,
                                hasBranches = forkContext != null,
                                canInviteGroup = canInviteGroup,
                                canViewGroup = canViewGroup,
                                groupManage = currentGroupManage,
                                onTranscriptTool = { tool -> openTranscriptTool(tool) },
                                onOpenBranches = forkCoordinator::showForkComparison,
                                onInviteGroup = openInviteGroup,
                                onViewGroup = groupWorkgroup::openMembers,
                                onOpenGroupManage = groupWorkgroup::openGroupManage,
                                onReview =
                                    collaboration?.let { target ->
                                        {
                                            if (state.current !== session || taskAccess.resolve(target) !== session) {
                                                state.hint = CHANGED_ROUTE_OWNER
                                            } else if (reviewSourceKey(target) == null) {
                                                state.hint = "请先开始一段对话。评审记录会保存在这里。"
                                            } else {
                                                groupWorkgroup.openIndependentReview(target)
                                            }
                                        }
                                    },
                                onDelegate =
                                    collaboration?.let { target ->
                                        {
                                            if (state.current === session && taskAccess.resolve(target) === session) {
                                                groupWorkgroup.openDelegateDraft(target)
                                            } else {
                                                state.hint = CHANGED_ROUTE_OWNER
                                            }
                                        }
                                    },
                                onReference =
                                    if (destination != null && !minimal && session.queue.draftReferences?.valid != false) {
                                        { referenceControls.show() }
                                    } else {
                                        null
                                    },
                            )
                        val activeChatRuntimeSummary =
                            activeChatProfile
                                ?.takeIf { showSessionHistory }
                                ?.let { capabilitySnapshots[it] }
                                ?.takeIf { !it.runtimeLoading && it.runtimeError == null }
                                ?.runtimeSummary
                                ?.takeIf { it.hasContent }
                        val isPrivateAuthority =
                            currentRoom == null &&
                                showVerifiedHistory &&
                                !session.previewUnavailable &&
                                !session.directoryViewOnly &&
                                activeChatProfile != null &&
                                !taskAccess.sessionHidden(activeChatProfile, session.sessionId) &&
                                !taskAccess.sessionHidden(activeChatProfile, session.storedSessionId) &&
                                canChat(activeChatProfile) &&
                                isPrivateAuthorityContract(chatContracts[activeChatProfile])
                        val currentHistoryFingerprint =
                            if (activeChatProfile != null) {
                                session.historySessionId
                                    ?.takeIf(String::isNotBlank)
                                    ?.let { sid -> historyLoader.fingerprint(profileSessionKey(activeChatProfile, sid)) }
                            } else {
                                null
                            }
                        val authoritativeHistoryCurrent =
                            isPrivateAuthority &&
                                session.sessionId != null &&
                                !session.showingPreview &&
                                session.forkPreview.isEmpty() &&
                                session.historyRequest == null &&
                                !session.replaceHistoryOnNextFetch &&
                                currentHistoryFingerprint != null &&
                                session.appliedHistory == currentHistoryFingerprint
                        val privateIssue =
                            activeChatProfile?.let { profile ->
                                privateControlIssue(
                                    profiles.directoryVerified,
                                    profiles.directoryDenied,
                                    canChat(profile),
                                    chatContracts[profile],
                                    capabilitySnapshots[profile],
                                    networkOnline,
                                    restricted = networkRestricted,
                                )
                            }
                        val modelRouteIssue = privateIssue ?: if (!networkOnline) ControlIssue.Offline else null
                        val modelGrant =
                            activeChatProfile?.let { profile ->
                                profiles.avatarGrant(profile)?.takeIf { grant ->
                                    currentRoom == null &&
                                        showVerifiedHistory &&
                                        !session.previewUnavailable &&
                                        !session.directoryViewOnly &&
                                        !isSessionDenied(session) &&
                                        isPrivateAuthorityContract(chatContracts[profile]) &&
                                        profiles.canReceiveChat(profile, grant)
                                }
                            }
                        val readableCatalog =
                            sprint.modelCatalogFor(activeChatProfile, uiAuth)?.takeIf {
                                modelGrant != null &&
                                    modelRouteIssue != ControlIssue.Denied &&
                                    sprint.sessionParameters[session.key]?.modelIssue != ControlIssue.Denied
                            }
                        val lastKnownModel = activeChatProfile?.let(sprint::lastKnownModel)
                        val directoryProbing =
                            isDirectoryProbing(
                                directoryVerified = profiles.directoryVerified,
                                directoryDenied = profiles.directoryDenied,
                                directoryError = profiles.directoryError,
                                directoryLoading = profiles.directoryLoading,
                                online = networkOnline,
                            )
                        val activeCatalogLoading = activeChatProfile?.let { sprint.modelCatalogLoading[it] == true } == true
                        val activeRouteLoading =
                            if (!profiles.directoryVerified) {
                                directoryProbing
                            } else {
                                activeChatProfile?.let { capabilitySnapshots[it]?.runtimeLoading == true } == true
                            }
                        val activeRawCatalogIssue = activeChatProfile?.let { sprint.modelCatalogIssues[it] }
                        val activeChoiceAvailability =
                            resolveChoiceAvailability(
                                routeIssue = modelRouteIssue,
                                routeLoading = activeRouteLoading,
                                hasCatalog = readableCatalog != null,
                                rawCatalogIssue = activeRawCatalogIssue,
                                catalogLoading = activeCatalogLoading,
                            )
                        val activeParamState =
                            if (currentRoom == null &&
                                showVerifiedHistory &&
                                activeChatProfile != null &&
                                session.sessionId != null &&
                                !session.placeholderSid &&
                                !session.previewUnavailable &&
                                !session.directoryViewOnly &&
                                !isSessionDenied(session)
                            ) {
                                val known = sprint.sessionParameters[session.key]?.takeIf { isPrivateAuthority || readableCatalog != null }
                                val catalog = readableCatalog
                                val realCatalogIssue = activeChoiceAvailability.realCatalogIssue
                                val realRouteIssue = activeChoiceAvailability.realRouteIssue
                                val base =
                                    known?.forCatalog(catalog)
                                        ?: lastKnownModel?.toOptimisticParameters(
                                            canSwitchModel = false,
                                            canSwitchReasoning = false,
                                        )
                                        ?: SessionParameterState()
                                if (known == null && lastKnownModel == null && realRouteIssue == null && realCatalogIssue == null) {
                                    base
                                } else {
                                    base.withRestrictions(realRouteIssue, realCatalogIssue)
                                }
                            } else {
                                null
                            }
                        val activeContextSummary =
                            if (isPrivateAuthority) {
                                sprint.contextSummaries[session.key]?.takeIf { it.belongsToModel(activeParamState?.model.orEmpty()) }
                            } else {
                                null
                            }
                        val choices =
                            rememberRootChatSessionChoicesHost(
                                choicesState = choicesState,
                                state = state,
                                session = session,
                                activeChatProfile = activeChatProfile,
                                uiAuth = uiAuth,
                                minimal = minimal,
                                isPrivateAuthority = isPrivateAuthority,
                                isInGroupRoom = currentRoom != null,
                                showVerifiedHistory = showVerifiedHistory,
                                modelGrant = modelGrant,
                                modelRouteIssue = modelRouteIssue,
                                activeRuntimeIssue = activeChatProfile?.let { capabilitySnapshots[it]?.runtimeIssue },
                                activeChatRuntimeSummary = activeChatRuntimeSummary,
                                activeChoiceAvailability = activeChoiceAvailability,
                                activeParamState = activeParamState,
                                activeContextSummary = activeContextSummary,
                                readableCatalog = readableCatalog,
                                lastKnownModel = lastKnownModel,
                                activeRouteLoading = activeRouteLoading,
                                pendingChoice = pendingChoice,
                                networkRevision = networkRevision,
                                features = wave2.hermesFeatures(api),
                                sprint = sprint,
                                profiles = profiles,
                                parity = parity,
                                taskAccess = taskAccess,
                                botPreferences = botPreferences,
                                navigation = navigation,
                                historyLoader = historyLoader,
                                directoryPolling = directoryPolling,
                                canChat = ::canChat,
                                isSessionDenied = ::isSessionDenied,
                                recheckModelChoices = ::recheckModelChoices,
                                requestExplicitControlAttach = ::requestExplicitControlAttach,
                                handle401 = ::handle401,
                            )
                        val sessionChoices = choices.sessionChoices
                        val openModelParameters = choices.openModelParameters
                        val openContextUsage = choices.openContextUsage
                        val compactActiveSession = choices.compactActiveSession
                        val reviewSessionControl = choices.reviewSessionControl
                        val activeSidForWave2 = session.historySessionId ?: session.sessionId ?: session.storedSessionId
                        val artifactOwner = activeChatProfile?.let(wave2.libraryIndex::observedOwner)
                        LaunchedEffect(
                            session,
                            activeChatProfile,
                            activeSidForWave2,
                            session.historyEpoch,
                            session.accessRevision,
                            session.messages,
                            artifactOwner,
                            showVerifiedHistory,
                            session.directoryViewOnly,
                        ) {
                            if (!showVerifiedHistory ||
                                isSessionDenied(session) ||
                                session.directoryViewOnly ||
                                historyLoader.crossesForkBoundary(session)
                            ) {
                                return@LaunchedEffect
                            }
                            wave2.trackSessionIdentity(session.key, activeChatProfile, activeSidForWave2)
                            wave2.seedReactionsFromHistory(session)
                            if (currentRoom == null &&
                                artifactOwner != null &&
                                !session.showingPreview &&
                                !session.directoryLegacy &&
                                !session.placeholderSid &&
                                !session.previewUnavailable &&
                                !activeChatProfile.isNullOrBlank() &&
                                session.botProfile == activeChatProfile &&
                                !activeSidForWave2.isNullOrBlank() &&
                                session.messages.isNotEmpty()
                            ) {
                                val expectedHistory = session.historySessionId
                                val expectedEpoch = session.historyEpoch
                                val expectedOwner = artifactOwner
                                val ambiguousRefreshed =
                                    java.util.concurrent.atomic
                                        .AtomicBoolean(false)
                                wave2.indexSessionMessages(
                                    activeChatProfile,
                                    activeSidForWave2,
                                    session.displayTitle,
                                    session.messages,
                                    parity.receiveVerifiedTools(api, taskAccess, session, wave2.libraryIndex, live = false),
                                    onAmbiguousCallId = {
                                        if (ambiguousRefreshed.compareAndSet(false, true) &&
                                            state.current === session &&
                                            !isSessionDenied(session) &&
                                            !historyLoader.crossesForkBoundary(session) &&
                                            session.historySessionId == expectedHistory &&
                                            session.historyEpoch == expectedEpoch &&
                                            wave2.libraryIndex.sourceOwner(activeChatProfile) == expectedOwner
                                        ) {
                                            historyLoader.requestSessionHistory(session, force = true)
                                        }
                                    },
                                )
                                parity.observeArtifacts(
                                    api,
                                    taskAccess,
                                    taskAccess.locate(session),
                                    session,
                                    session.messages,
                                    wave2.libraryIndex,
                                )
                            }
                        }
                        val mentionCandidates =
                            remember(verifiedRoutes, profiles.summaries, currentRoom?.members) {
                                val seated = currentRoom?.members?.mapTo(mutableSetOf()) { it.profile }.orEmpty()
                                verifiedRoutes.map { prof ->
                                    BotMentionCandidate(
                                        profile = prof,
                                        displayName = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof,
                                        isSeatedInGroup = prof in seated,
                                    )
                                }
                            }
                        val handoffProfile =
                            activeChatProfile?.takeIf {
                                !minimal && isPrivateAuthority && session.botProfile == it && !session.sessionId.isNullOrBlank()
                            }
                        val sendFromComposer: (String) -> Unit = { text ->
                            turnCommands.send(session, text, fromEditor = true, rememberInput = true)
                        }

                        fun currentVoiceGrant() = activeChatProfile?.takeIf(::canChat)?.let(profiles::avatarGrant)
                        val voiceGrant = currentVoiceGrant()
                        BindForegroundVoiceReplies(foregroundReplies, activity.lifecycle, session, activeChatProfile, voiceGrant) {
                            state.logged &&
                                state.authGeneration == uiAuth &&
                                state.current === session &&
                                voiceGrant != null &&
                                voiceGrant == currentVoiceGrant() &&
                                canDisplayProfile(session.botProfile) &&
                                currentRoom == null &&
                                !isSessionDenied(session) &&
                                navigation.page == HomePage.Chat &&
                                workspace == null &&
                                !drawer.isOpen
                        }
                        val startVoiceForCurrentSession =
                            rememberVoiceInput(
                                state = state,
                                session = session,
                                profile = activeChatProfile,
                                controller = wave2,
                                grant = ::currentVoiceGrant,
                                canRecord = {
                                    val actual = session.botProfile ?: profiles.directory?.defaultProfile
                                    actual == activeChatProfile &&
                                        canChat(actual) &&
                                        canEditTarget(session) &&
                                        !isSessionDenied(session) &&
                                        currentRoom == null &&
                                        navigation.page == HomePage.Chat &&
                                        workspace == null &&
                                        !drawer.isOpen
                                },
                                onSend = { text ->
                                    if (session.input == text &&
                                        !attachmentIntake.isImporting(session) &&
                                        blockedCommandNotice(text) == null
                                    ) {
                                        turnCommands.send(session, text, fromEditor = true)
                                    }
                                },
                                onUnauthorized = ::handle401,
                            )
                        RootChatTopBarAndSplitPanelHost(
                            activity = activity,
                            api = api,
                            accountKey = accountKey,
                            dashboardAccount = dashboardAccount,
                            state = state,
                            session = session,
                            uiAuth = uiAuth,
                            minimal = minimal,
                            isPrivateAuthority = isPrivateAuthority,
                            currentRoom = currentRoom,
                            showVerifiedHistory = showVerifiedHistory,
                            showSessionHistory = showSessionHistory,
                            activeChatProfile = activeChatProfile,
                            primaryBot = primaryBot,
                            scheduleProfile = scheduleProfile,
                            currentInstanceName = currentInstanceName,
                            currentGroupWorking = currentGroupWorking,
                            routes = routes,
                            verifiedRoutes = verifiedRoutes,
                            authorizedBotPairs = authorizedBotPairs,
                            hostedGroupCronTargets = hostedGroupCronTargets,
                            authorizedCronRoomWires = authorizedCronRoomWires,
                            splitSubagentRoster = splitSubagentRoster,
                            splitWorktrees = splitWorktrees,
                            splitWindowAllowed = splitWindowAllowed,
                            availableSplitPanes = availableSplitPanes,
                            splitCompactHeight = splitCompactHeight,
                            activeParamState = activeParamState,
                            activeContextSummary = activeContextSummary,
                            openModelParameters = openModelParameters,
                            openContextUsage = openContextUsage,
                            compactActiveSession = compactActiveSession,
                            inlineQuestion = inlineQuestion,
                            directQuestion = directQuestion,
                            firstQuestion = firstQuestion,
                            sharedContent = sharedContent,
                            shareLocale = shareLocale,
                            shareAccountLabel = ::shareAccountLabel,
                            canPlaceQuestion = canPlaceQuestion,
                            onChooseQuestion = { chooseQuestion = true },
                            transcriptRequest = transcriptRequest,
                            workspaceOpen = workspace != null,
                            navigation = navigation,
                            scheduleNavigation = scheduleNavigation,
                            drawer = drawer,
                            profiles = profiles,
                            sprint = sprint,
                            wave2 = wave2,
                            parity = parity,
                            groups = groups,
                            workspaces = workspaces,
                            scheduledDrafts = scheduledDrafts,
                            accountLibrary = accountLibrary,
                            libraryActions = libraryActions,
                            directoryRouter = directoryRouter,
                            directoryPolling = directoryPolling,
                            historyLoader = historyLoader,
                            observationCoordinator = observationCoordinator,
                            taskAccess = taskAccess,
                            resultAccess = resultAccess,
                            resultCoordinator = resultCoordinator,
                            sessionNavigation = sessionNavigation,
                            botPreferences = botPreferences,
                            organization = organization,
                            displaySettings = displaySettings,
                            editRows = editRows,
                            sidebarMutations = sidebarMutations,
                            structuredActions = structuredActions,
                            archivedForkChildKeys = archivedForkChildKeys,
                            subagentControlClient = subagentControlClient,
                            canDisplayProfile = ::canDisplayProfile,
                            canListSessions = ::canListSessions,
                            canChat = ::canChat,
                            canEditTarget = ::canEditTarget,
                            canChangeTab = ::canChangeTab,
                            isSessionDenied = ::isSessionDenied,
                            roomSlot = ::roomSlot,
                            addKanbanQuote = ::addKanbanQuote,
                            openScheduledInquiry = forkCoordinator::openScheduledInquiry,
                            openSidebar = openSidebar,
                            openSearch = ::openSearch,
                            openDirectory = ::openDirectory,
                            newChat = ::newChat,
                            navigateTab = ::navigateTab,
                            backToMessages = ::backToMessages,
                            switchTo = ::switchTo,
                            localSnapshot = ::localSnapshot,
                            revealDestinationChat = ::revealDestinationChat,
                            startBubbleMessage = { s, message, key ->
                                turnCommands.sendPlainText(s, message, key)
                            },
                            handle401 = ::handle401,
                        ) { sidePanel, panelVisible, topBarActions ->
                                    Box(Modifier.weight(1f).fillMaxWidth()) {
                                        Column(Modifier.fillMaxSize()) {
                                            val weighted = Modifier.weight(1f)
                                            if (minimal && (chatHeight >= 390.dp || chatHeight >= 260.dp && session.live == null)) {
                                                pendingGroupBanner()
                                            }
                                            val resumeComposerQueue by rememberUpdatedState<
                                                (
                                                    SessionState,
                                                    QueuedPrompt,
                                                ) -> Unit,
                                            > { target, head ->
                                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                    turnCommands.dispatchQueued(
                                                        s = target,
                                                        item = head,
                                                    )
                                                }
                                            }
                                            // key 保证切换会话时滚动位置、打字机、跟随状态整套重建
                                            SessionDeliveryHost(session, currentRoom) {
                                                if (currentRoom == null &&
                                                    !session.placeholderSid &&
                                                    session.sessionId != null &&
                                                    isSessionDenied(session)
                                                ) {
                                                    Column(weighted.fillMaxWidth(), verticalArrangement = Arrangement.Center) {
                                                        RootConversationRecheckHost(
                                                            current = session,
                                                            state = state,
                                                            api = api,
                                                            profiles = profiles,
                                                            accountKey = accountKey,
                                                            sprint = sprint,
                                                            personalAccess = personalAccess,
                                                            persistence = persistence,
                                                            directoryOwner = directoryOwner,
                                                            canListSessions = ::canListSessions,
                                                            onUnauthorized = ::handle401,
                                                            onOpenTarget = { target ->
                                                                openLocalEntry(
                                                                    ConversationReads.Entry(target, localSnapshot(target)),
                                                                )
                                                            },
                                                        )
                                                    }
                                                    return@SessionDeliveryHost
                                                }
                                                val drawerLeavesChatVisible = LocalDrawerLeavesChatVisible.current
                                                val panelCoversChat by rememberUpdatedState(panelVisible)

                                                fun mayReadNow(): Boolean =
                                                    drawerLeavesChatVisible() &&
                                                        workspace == null &&
                                                        navigation.page == HomePage.Chat &&
                                                        navigation.overlay == null &&
                                                        !parity.commandPaletteController.visible &&
                                                        parity.review == null &&
                                                        parity.stopRequest == null &&
                                                        !multiSelectDeleteMode &&
                                                        !scheduleNavigation.sidePanelOpen &&
                                                        inboxState.effectiveRequestedRooms(minimal) == null &&
                                                        !hasPendingReview() &&
                                                        !referenceControls.visible &&
                                                        !panelCoversChat &&
                                                        drawer.currentValue == DrawerValue.Closed &&
                                                        drawer.targetValue == DrawerValue.Closed &&
                                                        wave2.splitState.activePane == null &&
                                                        (if (currentRoom == null) showVerifiedHistory else showSessionHistory) &&
                                                        !isSessionDenied(session)
                                                val mayRead = mayReadNow()
                                                val liveBannerRegRevision by MobileRegistration.revision.collectAsState()
                                                val liveBannerSubject =
                                                    remember(ctx, api.origin, dashboardAccount, activeChatProfile, liveBannerRegRevision) {
                                                        resolveActiveMobileGrantSubject(ctx, api, dashboardAccount, activeChatProfile)
                                                    }
                                                val liveBannerEntries by parity.mobileCoordinator.ledgerFlow.collectAsState()
                                                val liveExecutionBannerActive =
                                                    liveBannerSubject != null &&
                                                        liveBannerEntries.any {
                                                            it.subject.matches(
                                                                liveBannerSubject,
                                                            ) &&
                                                                !it.status.terminal
                                                        }
                                                mobileActions?.Banner(
                                                    session = session,
                                                    visible = mayRead && currentRoom == null,
                                                    suppressBanner = liveExecutionBannerActive,
                                                )
                                                ForegroundMobileGrantReceiver(
                                                    account = dashboardAccount,
                                                    profile = activeChatProfile,
                                                    inPrivateChatForeground =
                                                        mayRead &&
                                                            handoffPrivateChat() &&
                                                            state.queueRestoreReady &&
                                                            !inboxState.showResults &&
                                                            inboxState.openResult == null &&
                                                            canChat(activeChatProfile),
                                                    hasExplicitActionChatSession = mobileActions?.current != null,
                                                    activeSessionId = session.sessionId,
                                                    receiptNotice = { account, bot, reviewScope ->
                                                        val label = botFilterOptions.firstOrNull { it.profile == bot }?.label ?: bot
                                                        val sid = session.historySessionId
                                                        val access = session.accessRevision
                                                        key(session, sid, access) {
                                                            MobileChatReceiptBanner(
                                                                account,
                                                                bot,
                                                                label,
                                                                parity.mobileGrantStore,
                                                                resultCoordinator.resultLock,
                                                                liveBannerEntries,
                                                                reviewScope = reviewScope,
                                                                visible = {
                                                                    navigation.workspace == null &&
                                                                        sid == session.historySessionId &&
                                                                        access == session.accessRevision &&
                                                                        mayReadNow() &&
                                                                        handoffAccountReady() &&
                                                                        handoffPrivateChat() &&
                                                                        canShowHandoff(bot) &&
                                                                        session.botProfile == bot &&
                                                                        !inboxState.showResults &&
                                                                        inboxState.openResult == null &&
                                                                        mobileActions?.current == null &&
                                                                        !liveExecutionBannerActive
                                                                },
                                                                notice = { state.hint = it },
                                                            )
                                                        }
                                                    },
                                                    pendingNotice = { subject, failure ->
                                                        mobileHandoffs.firstOrNull { it.subject.matches(subject) }?.let { item ->
                                                            ForegroundHandoffBanner(
                                                                item,
                                                                item.botLabel(botFilterOptions),
                                                                recovery = failure?.let { recoverHandoff(item, it, ::mayReadNow) },
                                                            )
                                                        }
                                                    },
                                                )

                                                fun readingAllowed() =
                                                    mayReadNow() &&
                                                        currentRoom == null &&
                                                        state.logged &&
                                                        state.authGeneration == uiAuth &&
                                                        canChat(session.botProfile) &&
                                                        canListSessions(session.botProfile) &&
                                                        navigation.page == HomePage.Chat &&
                                                        state.current === session
                                                val onConversationDisplayed: @Composable (Boolean) -> Unit = { visible ->
                                                    resultAccess.reads.AcknowledgeEntry(
                                                        session,
                                                        visible && mayRead,
                                                        state.authGeneration == uiAuth &&
                                                            !isSessionDenied(session) &&
                                                            if (currentRoom == null) {
                                                                canListSessions(session.botProfile)
                                                            } else {
                                                                canDisplayProfile(currentRoom.profile) && groups.canReadRoom(currentRoom)
                                                            },
                                                        currentRoom?.let(groups::captureRoomRead),
                                                    )
                                                    ReadingPresence(
                                                        activity,
                                                        api.nativeGateway,
                                                        dashboardAccount?.storage?.identity ?: accountKey,
                                                        resultInbox,
                                                        session,
                                                        visible && mayRead && readingAllowed(),
                                                        ::readingAllowed,
                                                    )
                                                }
                                                val librarySessionId = session.historySessionId
                                                val libraryProfile = session.botProfile
                                                val sharing =
                                                    if (transcriptAvailable && !minimal) {
                                                        val historyEpoch = session.historyEpoch
                                                        val roomRead = currentRoom?.let(groups::captureRoomRead)
                                                        val groupGrant =
                                                            currentRoom?.let {
                                                                api.nativeGateway.phoneProfileAccess(
                                                                    it.profile,
                                                                )
                                                            }
                                                        val privateRows = session.displayHistory
                                                        val groupRows = currentRoom?.let { groups.history(it).events }.orEmpty()
                                                        val owner = if (currentRoom == null) taskAccess.locate(session) else null

                                                        fun allowed() =
                                                            state.logged &&
                                                                uiAuth == state.authGeneration &&
                                                                state.current === session &&
                                                                historyEpoch == session.historyEpoch &&
                                                                librarySessionId == session.historySessionId &&
                                                                libraryProfile == session.botProfile &&
                                                                canDisplayProfile(libraryProfile) &&
                                                                !isSessionDenied(session) &&
                                                                (currentRoom != null || !historyLoader.crossesForkBoundary(session)) &&
                                                                (
                                                                    if (currentRoom == null) {
                                                                        session.hostedRoomKey == null &&
                                                                            taskAccess.resolve(owner) === session
                                                                    } else {
                                                                        currentRoom.key == session.hostedRoomKey &&
                                                                            roomRead?.invoke() == true &&
                                                                            groupGrant?.current == true
                                                                    }
                                                                )
                                                        TranscriptSharing(
                                                            allowed = ::allowed,
                                                            sources = { excerpt ->
                                                                allowed() &&
                                                                    if (currentRoom == null) {
                                                                        excerpt.samePrivateSources(privateRows, session.displayHistory)
                                                                    } else {
                                                                        excerpt.sameGroupSources(
                                                                            groupRows,
                                                                            groups.history(currentRoom).events,
                                                                        )
                                                                    }
                                                            },
                                                            keep =
                                                                if (currentRoom == null &&
                                                                    mayRead &&
                                                                    allowed() &&
                                                                    libraryProfile != null &&
                                                                    librarySessionId != null &&
                                                                    !session.directoryLegacy &&
                                                                    !session.showingPreview
                                                                ) {
                                                                    { message, body, image ->
                                                                        if (allowed() &&
                                                                            session.displayedOriginal(message) != null &&
                                                                            accountLibrary.keep(
                                                                                libraryProfile,
                                                                                librarySessionId,
                                                                                session,
                                                                                message,
                                                                                body,
                                                                                image,
                                                                            )
                                                                        ) {
                                                                            state.hint =
                                                                                if (image == null &&
                                                                                    body.length > MAX_LIBRARY_PAYLOAD_CHARS
                                                                                ) {
                                                                                    "内容较长。已将摘要保留到成果。"
                                                                                } else {
                                                                                    "已保留到成果"
                                                                                }
                                                                        } else if (state.current === session &&
                                                                            uiAuth == state.authGeneration
                                                                        ) {
                                                                            state.hint = "未能保留。请核对原消息和本机文件。"
                                                                        }
                                                                    }
                                                                } else {
                                                                    null
                                                                },
                                                            photos = { entry, index ->
                                                                if (!allowed()) {
                                                                    null
                                                                } else {
                                                                    accountLibrary.transcriptImage(
                                                                        session,
                                                                        currentRoom,
                                                                        entry,
                                                                        index,
                                                                        ::allowed,
                                                                    ) {
                                                                        sprint.messageAttachmentsFor(session, it)
                                                                    }
                                                                }
                                                            },
                                                            open =
                                                                if (mayRead && allowed()) {
                                                                    { origin ->
                                                                        if (allowed()) {
                                                                            transcriptRequest =
                                                                                TranscriptRequest(TranscriptTool.Share, origin)
                                                                        }
                                                                    }
                                                                } else {
                                                                    null
                                                                },
                                                        )
                                                    } else {
                                                        null
                                                    }
                                                val sessionKeys =
                                                    if (mayRead && showVerifiedHistory && currentRoom == null) {
                                                        val id = session.historySessionId?.let { profileSessionKey(session.botProfile, it) }
                                                        val index = directoryRouter.identityIndex()
                                                        if (index.crossesForkBoundary(session)) {
                                                            emptySet()
                                                        } else {
                                                            index.findDirectoryEntry(session)?.let {
                                                                index.normalizedForRouting(it).routingKeys(
                                                                    index.forkChildKeys,
                                                                    currentForkParentMap(),
                                                                )
                                                            }
                                                                ?: setOfNotNull(id)
                                                        }
                                                    } else {
                                                        emptySet()
                                                    }
                                                LaunchedEffect(timelineReading, session.historySessionId, mayRead, currentRoom) {
                                                    if (mayRead && currentRoom == null && !session.historySessionId.isNullOrBlank()) {
                                                        timelineReading.loadAllProgressively()
                                                    }
                                                }
                                                ParityChatInlineBanners(
                                                    parity = parity,
                                                    api = api,
                                                    dashboardAccount = dashboardAccount,
                                                    activeProfile = activeChatProfile ?: primaryBot,
                                                    session = session,
                                                    commandCenterSnapshot = resultAccess.taskSnapshot,
                                                    onRequestStop = { item -> parity.chooseStop(session, item.source.location, item) },
                                                    minimal = minimal,
                                                    onJumpToCommandCenterItem = { item ->
                                                        item.source.result?.let(resultCoordinator::showResultDetails)
                                                            ?: resultCoordinator.reviewTask(item)
                                                    },
                                                )
                                                val currentSessionHistoryError = session.historyError
                                                LaunchedEffect(currentSessionHistoryError, session.key) {
                                                    val errText =
                                                        currentSessionHistoryError?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
                                                    parity.errorRecoveryController.recoveries.record(
                                                        taskAccess,
                                                        session,
                                                        ErrorSignal(
                                                            rawMessage = errText,
                                                            partialState = ErrorPartialExecutionState(draftPreserved = false),
                                                            serverOrigin = api.origin.toString().trimEnd('/'),
                                                            accountId = accountKey,
                                                            botProfile = session.botProfile,
                                                            sessionId = session.sessionId ?: session.key,
                                                        ),
                                                        RecoveryKind.History,
                                                    )
                                                }
                                                val activeChatBotKey = activeChatProfile ?: primaryBot ?: "default"
                                                val activeChatLiveMetrics =
                                                    SessionLiveMetrics(
                                                        model =
                                                            activeParamState?.model?.ifBlank { null }
                                                                ?: activeContextSummary?.model?.ifBlank { null }
                                                                ?: sprint.modelCatalogFor(activeChatBotKey)?.currentModel?.ifBlank { null },
                                                        activeProfile = activeChatBotKey,
                                                        reasoningEffort = activeParamState?.reasoningEffort,
                                                        cacheReadTokens = activeContextSummary?.cacheReadTokens,
                                                        cacheHitRate = activeParamState?.promptCacheHitPercent?.let { it / 100.0 },
                                                        contextUsedTokens = activeContextSummary?.knownUsedTokens,
                                                        contextWindowTokens = activeContextSummary?.maxTokens?.takeIf { it > 0 },
                                                        contextEstimated = activeContextSummary?.estimated == true,
                                                        tokensPerSecond = activeContextSummary?.tokensPerSecond,
                                                    )
                                                val slashHandle =
                                                    rememberRootChatSlashAndReplyHost(
                                                        session = session,
                                                        state = state,
                                                        uiAuth = uiAuth,
                                                        isInGroupRoom = currentRoom != null,
                                                        showVerifiedHistory = showVerifiedHistory,
                                                        isPrivateAuthority = isPrivateAuthority,
                                                        authoritativeHistoryCurrent = authoritativeHistoryCurrent,
                                                        sessionChoices = sessionChoices,
                                                        activeParamState = activeParamState,
                                                        privateIssue = privateIssue,
                                                        openContextUsage = openContextUsage,
                                                        handoffProfile = handoffProfile,
                                                        runtimeCapabilities = activeChatRuntimeSummary?.capabilities.orEmpty(),
                                                        sprint = sprint,
                                                        taskAccess = taskAccess,
                                                        parity = parity,
                                                        navigation = navigation,
                                                        mayReadNow = ::mayReadNow,
                                                        canEditTarget = ::canEditTarget,
                                                        canChat = ::canChat,
                                                    )
                                                val reviewedTask = slashHandle.reviewedTask
                                                val commandRoute = slashHandle.commandRoute
                                                val pendingRewrite = slashHandle.pendingRewrite
                                                val stillPendingRewrite = slashHandle.stillPendingRewrite
                                                val chatSlashCaps = slashHandle.chatSlashCaps
                                                val retainsReplyTarget = slashHandle.retainsReplyTarget
                                                val replyVisible = slashHandle.replyVisible
                                                val mayReply = slashHandle.mayReply
                                                val chooseCommandStop = slashHandle.chooseCommandStop
                                                val rewindActions =
                                                    rememberRootChatRewindActions(
                                                        session = session,
                                                        state = state,
                                                        activeChatProfile = activeChatProfile,
                                                        uiAuth = uiAuth,
                                                        authoritativeHistoryCurrent = authoritativeHistoryCurrent,
                                                        isPrivateAuthority = isPrivateAuthority,
                                                        expectedHistoryFingerprint = currentHistoryFingerprint,
                                                        commandRoute = commandRoute,
                                                        stillPendingRewrite = stillPendingRewrite,
                                                        sprint = sprint,
                                                        taskAccess = taskAccess,
                                                        historyLoader = historyLoader,
                                                        attachmentStore = attachmentStore,
                                                        canChat = ::canChat,
                                                        canEditTarget = ::canEditTarget,
                                                        supportsStructuredReply = { prof ->
                                                            chatContracts[prof] == NativeChatContract.SessionAuthority &&
                                                                wave2.hermesFeatures(api).structuredReply
                                                        },
                                                        onApplyLocalRewind = { targetId, newHeadId ->
                                                            turnCommands.applyLocalRewind(session, targetId, newHeadId)
                                                        },
                                                        onSubmitRewoundTurn = { subId, draft, submitFiles, reply ->
                                                            turnCommands.submitRewoundTurn(session, subId, draft, submitFiles, reply)
                                                        },
                                                        handle401 = ::handle401,
                                                    )
                                                val readChild: ((SubagentReadingRequest) -> Unit)? =
                                                    if (SplitSecondaryPane.SUBAGENT !in availableSplitPanes ||
                                                        sidePanel == null &&
                                                        wave2.splitState.activePane == null ||
                                                        currentRoom != null ||
                                                        !showVerifiedHistory ||
                                                        minimal
                                                    ) {
                                                        null
                                                    } else {
                                                        { request ->
                                                            if (state.logged &&
                                                                state.authGeneration == uiAuth &&
                                                                state.current === session &&
                                                                !isSessionDenied(session) &&
                                                                !historyLoader.crossesForkBoundary(session) &&
                                                                canDisplayProfile(activeChatProfile) &&
                                                                !session.previewUnavailable &&
                                                                scheduleNavigation.canLeavePane()
                                                            ) {
                                                                topBarActions.openSubagentRequest(sidePanel, request)
                                                            }
                                                        }
                                                    }
                                                CompositionLocalProvider(
                                                    LocalShelfForkKeys provides archivedForkChildKeys,
                                                    LocalSubagentReader provides readChild,
                                                    LocalPromptGuard provides mayReply,
                                                    LocalComposerHistory provides inputHistoryFor(session),
                                                    LocalCapabilityManagementClient provides parity.capabilityClient,
                                                    LocalMemoryEditorClient provides parity.memoryClient,
                                                    LocalWebPreviewHost provides parity.webPreviewHost,
                                                    LocalWebDraft provides webDraft,
                                                    LocalAgentDistributionClient provides agentDistributionClient,
                                                    LocalBotProfileClient provides botProfileClient,
                                                    LocalSubagentControlClient provides subagentControlClient,
                                                    LocalAgentQuickPanelActions provides resultCoordinator.agentActions,
                                                    LocalApprovalJobSelectionStore provides approvalJobSelections,
                                                    LocalApprovalReviewContext provides
                                                        ApprovalReviewContext(
                                                            botName = activeChatProfile,
                                                            botProfile = activeChatProfile,
                                                            sessionLabel = session.title?.takeIf(String::isNotBlank),
                                                            sessionId = session.sessionId,
                                                            accountKey = accountKey,
                                                        ),
                                                    LocalNativeApprovalWithReason provides { turn, part, choice, reason ->
                                                        answerNativeApproval(
                                                            scope,
                                                            session,
                                                            turn,
                                                            part,
                                                            choice,
                                                            reason,
                                                            isPresented = replyVisible,
                                                            allowed = retainsReplyTarget,
                                                        )
                                                    },
                                                    LocalNativeApprovalWithInclude provides { turn, part, choice, reason, include ->
                                                        answerNativeApproval(
                                                            scope,
                                                            session,
                                                            turn,
                                                            part,
                                                            choice,
                                                            reason,
                                                            include,
                                                            isPresented = replyVisible,
                                                            allowed = retainsReplyTarget,
                                                        )
                                                    },
                                                ) {
                                                    val recovery = parity.errorRecoveryController.recoveries.ticket(session, taskAccess)
                                                    val inlineGoalQueue =
                                                        rememberChatInlineGoalQueueOwner(
                                                            sprint = sprint,
                                                            session = session,
                                                            activeChatProfile = activeChatProfile,
                                                            authGeneration = uiAuth,
                                                            isPrivateAuthority = isPrivateAuthority,
                                                            prefs = prefs,
                                                            taskAccess = taskAccess,
                                                            observationCoordinator = observationCoordinator,
                                                            features = wave2.hermesFeatures(api),
                                                            onUnauthorized = ::handle401,
                                                            isCurrentTarget = { profile ->
                                                                state.logged &&
                                                                    state.authGeneration == uiAuth &&
                                                                    state.current === session &&
                                                                    !isSessionDenied(session) &&
                                                                    !historyLoader.crossesForkBoundary(session) &&
                                                                    canChat(profile)
                                                            },
                                                            onInspectDetachedProgress = { coldStartRestore.retryHistory(session) },
                                                            onFollowGoalTurn = {
                                                                historyLoader.requestSessionHistory(session, force = true)
                                                                turnCommands.observeDirectorySession(session)
                                                            },
                                                            scope = scope,
                                                        )
                                                    val unavailableRouteRefresh =
                                                        rememberUnavailableRouteRefreshForSession(
                                                            session = session,
                                                            state = state,
                                                            api = api,
                                                            profiles = profiles,
                                                            sprint = sprint,
                                                            directoryRouter = directoryRouter,
                                                            taskAccess = taskAccess,
                                                            scope = scope,
                                                            canDisplayProfile = ::canDisplayProfile,
                                                            isSessionDenied = ::isSessionDenied,
                                                            retryLast = turnCommands::retryLast,
                                                            handle401 = ::handle401,
                                                        )
                                                    ChatScreen(
                                                        p = p,
                                                        recoveryActions =
                                                            if (recovery == null || currentRoom != null) {
                                                                null
                                                            } else {
                                                                { focus ->
                                                                    RootChatRecoveryActionsHost(
                                                                        recovery = recovery,
                                                                        focus = focus,
                                                                        session = session,
                                                                        state = state,
                                                                        parity = parity,
                                                                        taskAccess = taskAccess,
                                                                        navigation = navigation,
                                                                        isWorkspaceOpen = { workspace != null },
                                                                        sprint = sprint,
                                                                        activeParamState = activeParamState,
                                                                        compactActiveSession = compactActiveSession,
                                                                        reviewSessionControl = reviewSessionControl,
                                                                        canChat = ::canChat,
                                                                        canEditTarget = ::canEditTarget,
                                                                        onRetryHistory = { coldStartRestore.retryHistory(session) },
                                                                        onRetryLast = { turnCommands.retryLast(session) },
                                                                        onChangedDirectory = { directoryPolling.changed(it) },
                                                                        onSwitchServer = onSwitchServer,
                                                                        onOpenBotDraft = ::openBotDraft,
                                                                    )
                                                                }
                                                            },
                                                        libraryActions = libraryActions,
                                                        sidePanel = sidePanel,
                                                        session = session,
                                                        resultInbox = resultInbox.takeIf { mayRead && currentRoom == null },
                                                        onConversationDisplayed = onConversationDisplayed,
                                                        readState =
                                                            markers.takeIf {
                                                                mayRead &&
                                                                    state.logged &&
                                                                    state.authGeneration == uiAuth &&
                                                                    navigation.page == HomePage.Chat &&
                                                                    state.current === session
                                                            },
                                                        toolAccount =
                                                            dashboardAccount.takeIf {
                                                                state.logged &&
                                                                    uiAuth == state.authGeneration &&
                                                                    showVerifiedHistory &&
                                                                    currentRoom == null &&
                                                                    session.hostedRoomKey == null &&
                                                                    !isSessionDenied(session)
                                                            },
                                                        phoneAssistAccount =
                                                            dashboardAccount.takeIf {
                                                                mayRead &&
                                                                    currentRoom == null &&
                                                                    canChat(session.botProfile) &&
                                                                    state.current === session
                                                            },
                                                        references =
                                                            referenceControls.takeIf {
                                                                currentRoom == null && showVerifiedHistory && toolsEditable
                                                            },
                                                        onInsertInquiry = { request ->
                                                            if (state.current === session &&
                                                                session === state.composer &&
                                                                forkCoordinator.canPrepareInquiry(request, uiAuth) &&
                                                                session.prepareInquiry(request, accountKey, prefs, confirmed = true) ==
                                                                InquiryDestination.Inserted
                                                            ) {
                                                                persistence.persist()
                                                            } else {
                                                                session.feedback.report(SessionIssue.Sending, "无法插入问询，原有草稿已保留")
                                                            }
                                                        },
                                                        minimal = minimal,
                                                        unreadResults =
                                                            if (sessionKeys.isEmpty()) {
                                                                emptyList()
                                                            } else {
                                                                resultAccess.resultEntries.filter {
                                                                    it.unread &&
                                                                        sessionKeys.any(it.source::belongsToSession)
                                                                }
                                                            },
                                                        hint = state.hint,
                                                        allowHistory = showVerifiedHistory,
                                                        historyBlockedMessage =
                                                            if (mixedForkHistory) {
                                                                "这份草稿关联了两个会话。请从列表重新选择原会话。"
                                                            } else {
                                                                null
                                                            },
                                                        allowDraft = showSessionHistory,
                                                        allowChat =
                                                            currentRoom?.let { room ->
                                                                profiles.directoryVerified &&
                                                                    canDisplayProfile(room.profile) &&
                                                                    groups.canReadRoom(room) &&
                                                                    groups.supports(room.profile, "groups.send") &&
                                                                    (
                                                                        if (room.created) {
                                                                            groups
                                                                                .history(
                                                                                    room,
                                                                                ).driver
                                                                        } else {
                                                                            groups.supports(room.profile, "groups.create")
                                                                        }
                                                                    )
                                                            } ?: canChat(session.botProfile),
                                                        allowAttachments =
                                                            currentRoom == null ||
                                                                groups.supports(currentRoom.profile, "groups.attachment.upload"),
                                                        modifier = weighted,
                                                        assistantProfile = session.botProfile ?: botDirectory?.defaultProfile,
                                                        loadScope = state.appScope,
                                                        loadPage = {
                                                            sid,
                                                            offset,
                                                            ->
                                                            historyLoader.loadHistoryPage(
                                                                profileSessionKey(session.botProfile, sid),
                                                                offset,
                                                                pagination = session,
                                                            )
                                                        },
                                                        onSend = sendFromComposer,
                                                        onChooseOption = { card, option, onSettled ->
                                                            turnCommands.chooseCardOptionIfCurrent(
                                                                s = session,
                                                                card = card,
                                                                option = option,
                                                                isCurrent = {
                                                                    state.logged &&
                                                                        state.authGeneration == uiAuth &&
                                                                        state.current === session &&
                                                                        currentRoom == null &&
                                                                        !isSessionDenied(session)
                                                                },
                                                                onSettled = onSettled,
                                                            )
                                                        },
                                                        onRewriteAsNew =
                                                            when {
                                                                !mayRead || !toolsEditable || session.queue.hasSources -> null
                                                                currentRoom != null &&
                                                                    groups.pending(currentRoom) == null &&
                                                                    groups.followUp(currentRoom) == null ->
                                                                    { text, finishEdit ->
                                                                        state.logged &&
                                                                            uiAuth == state.authGeneration &&
                                                                            state.current === session &&
                                                                            groups.canReadRoom(currentRoom) &&
                                                                            roomSlot(session)?.let(groups::roomForDraft)?.key ==
                                                                            currentRoom.key &&
                                                                            groups.pending(currentRoom) == null &&
                                                                            groups.followUp(currentRoom) == null &&
                                                                            sendGroup(
                                                                                session,
                                                                                text,
                                                                                emptyList(),
                                                                                consumeDraft = false,
                                                                                finishEdit = finishEdit,
                                                                            )
                                                                    }
                                                                currentRoom == null &&
                                                                    chatContracts[activeChatProfile] == NativeChatContract.PlainDesktop ->
                                                                    { text, finishEdit ->
                                                                        val ok =
                                                                            state.logged &&
                                                                                uiAuth == state.authGeneration &&
                                                                                state.current === session &&
                                                                                canChat(session.botProfile) &&
                                                                                session.canSubmitInDirectory() &&
                                                                                session.live == null &&
                                                                                session.nativePending == null &&
                                                                                session.queue.entries.isEmpty()
                                                                        if (ok) {
                                                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                                                var handedOff = false
                                                                                try {
                                                                                    handedOff =
                                                                                        turnCommands.startNative(
                                                                                            session,
                                                                                            text,
                                                                                            Api.newIdempotencyKey(),
                                                                                            attachments = emptyList(),
                                                                                            consumeDraft = false,
                                                                                            rewrittenReply = session.rewriteReply,
                                                                                        )
                                                                                } finally {
                                                                                    finishEdit(handedOff)
                                                                                }
                                                                            }
                                                                        }
                                                                        ok
                                                                    }
                                                                else -> null
                                                            },
                                                        onStop = { turnCommands.stop(session, it) },
                                                        queue = session.queue,
                                                        runningInput = botPreferences.runningInput(),
                                                        queueActions =
                                                            remember(state, session, historyLoader) {
                                                                composerQueueActions(
                                                                    state = state,
                                                                    session = session,
                                                                    allowSend = { canChat(session.botProfile) },
                                                                    onResumeComposer = { head -> resumeComposerQueue(session, head) },
                                                                )
                                                            },
                                                        attachmentIntake = attachmentIntake,
                                                        onSendDroppedPhoto = turnCommands::sendDroppedPhoto,
                                                        locationSharingRoom = currentRoom,
                                                        groupHistory = currentRoom?.takeIf { transcriptAvailable }?.let(groups::history),
                                                        transcriptRequest = transcriptRequest,
                                                        sharing = sharing,
                                                        onCloseTranscriptTool = { transcriptRequest = null },
                                                        onQuote = { quote ->
                                                            state.current === session &&
                                                                canEditTarget(session) &&
                                                                session.appendToDraft(quote)
                                                        },
                                                        features = if (isPrivateAuthority) wave2.hermesFeatures(api) else HermesFeatures(),
                                                        nativeActions =
                                                            if (isPrivateAuthority &&
                                                                !minimal &&
                                                                !session.sessionId.isNullOrBlank()
                                                            ) {
                                                                rememberComposerActions(
                                                                    sprint,
                                                                    taskAccess,
                                                                    wave2,
                                                                    session,
                                                                    state,
                                                                    activeChatProfile,
                                                                    uiAuth,
                                                                    prefs,
                                                                    dashboardAccount?.storage?.identity ?: accountKey,
                                                                    attachmentStore,
                                                                    ::handle401,
                                                                    features = { wave2.hermesFeatures(api) },
                                                                    canReview = {
                                                                        SLASH_MEDIA_CAPABILITY in
                                                                            activeChatRuntimeSummary?.capabilities.orEmpty()
                                                                    },
                                                                    refreshHistory = {
                                                                        if (state.current === session && !isSessionDenied(session)) {
                                                                            historyLoader.requestSessionHistory(session, force = true)
                                                                        }
                                                                    },
                                                                    follow = {
                                                                        if (state.current === session && !isSessionDenied(session)) {
                                                                            historyLoader.requestSessionHistory(session, force = true)
                                                                            turnCommands.observeDirectorySession(session)
                                                                        }
                                                                    },
                                                                    current = {
                                                                        state.current === session &&
                                                                            canChat(activeChatProfile) &&
                                                                            !isSessionDenied(session) &&
                                                                            canEditTarget(session) &&
                                                                            navigation.page == HomePage.Chat &&
                                                                            workspace == null &&
                                                                            !attachmentIntake.isImporting(session) &&
                                                                            session.hasVerifiedWritableSource(
                                                                                state.directory,
                                                                                sprint.routinesSnapshots,
                                                                                sprint.archivedEntries.values.flatten(),
                                                                                state.knownForkLinks,
                                                                            )
                                                                    },
                                                                )
                                                            } else {
                                                                null
                                                            },
                                                        onReplyJump = { location ->
                                                            if (state.current === session &&
                                                                (if (currentRoom == null) showVerifiedHistory else showSessionHistory) &&
                                                                !isSessionDenied(session) &&
                                                                location.belongsTo(session)
                                                            ) {
                                                                if (location.reply?.message?.author != "user") {
                                                                    timelineReading.navigator.questionsOnlyReadingMode = false
                                                                }
                                                                inboxState.requestLocation(location)
                                                            }
                                                        },
                                                        onBranch = forkCoordinator::startFork,
                                                        onWorkgroupProposal =
                                                            if (currentRoom == null &&
                                                                (session.botProfile == null || session.botProfile == primaryBot)
                                                            ) {
                                                                { message, plan ->
                                                                    val source = workgroupStore.sourceFor(session, message)
                                                                    val originals = workgroupStore.originals(source)
                                                                    val readable = originals.filter(attachmentStore::hasFile)
                                                                    val messages = session.displayHistory
                                                                    val at = messages.indexOf(message)
                                                                    val user =
                                                                        if (at >
                                                                            0
                                                                        ) {
                                                                            messages.take(at).lastOrNull { it.role == "user" }
                                                                        } else {
                                                                            null
                                                                        }
                                                                    val origin =
                                                                        WorkgroupOrigin(
                                                                            source,
                                                                            primaryBot,
                                                                            excerpt =
                                                                                message
                                                                                    .workgroupMessageAction()
                                                                                    ?.displayed
                                                                                    ?.plainText
                                                                                    .orEmpty(),
                                                                            fileNames =
                                                                                (
                                                                                    user?.attachmentNames.orEmpty() +
                                                                                        originals.map {
                                                                                            it.name
                                                                                        }
                                                                                ).distinct() -
                                                                                    readable.map { it.name }.toSet(),
                                                                            localFiles = readable,
                                                                        )
                                                                    showMeeting(origin, plan)
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        forkingRow = forkAction.busyRow,
                                                        displayChoice = displaySettings.choice,
                                                        cachedMatch = searchState.resolveCachedMatchForSession(session),
                                                        sourceToReveal =
                                                            inboxState.requestedLocation?.takeIf {
                                                                it.sessionKey == session.key
                                                            },
                                                        promptToReveal =
                                                            inboxState.requestedPrompt?.takeIf {
                                                                it.sessionKey == session.key
                                                            },
                                                        onPromptRevealed = { inboxState.clearPrompt() },
                                                        onRevealGroupEvent = { eventId ->
                                                            currentRoom?.let {
                                                                inboxState.requestGroupEvent(
                                                                    GroupEventLocation(it.key, eventId),
                                                                )
                                                            }
                                                        },
                                                        onSourceRevealed = { inboxState.clearLocation(it) },
                                                        allowSessionApproval = isPrivateAuthority && session.hostedRoomKey == null,
                                                        progressiveLongerApproval = minimal,
                                                        onApproval = {
                                                            turn,
                                                            part,
                                                            choice,
                                                            ->
                                                            answerNativeApproval(
                                                                scope,
                                                                session,
                                                                turn,
                                                                part,
                                                                choice,
                                                                isPresented = replyVisible,
                                                                allowed = retainsReplyTarget,
                                                            )
                                                        },
                                                        onClarify = {
                                                            turn,
                                                            part,
                                                            skip,
                                                            ->
                                                            answerNativeClarification(
                                                                scope,
                                                                session,
                                                                turn,
                                                                part,
                                                                skip,
                                                                isPresented = replyVisible,
                                                                allowed = retainsReplyTarget,
                                                            )
                                                        },
                                                        onRetry =
                                                            taskAccess.locate(session).let { location ->
                                                                {
                                                                    turnCommands.retryLastIfActionable(
                                                                        taskAccess,
                                                                        location,
                                                                        session,
                                                                        RetryLastRequest(RetryLastIntent.InspectOnly),
                                                                    )
                                                                }
                                                            },
                                                        onRetryAction =
                                                            taskAccess.locate(session).let { location ->
                                                                { request ->
                                                                    turnCommands.retryLastIfActionable(
                                                                        taskAccess,
                                                                        location,
                                                                        session,
                                                                        request,
                                                                    )
                                                                }
                                                            },
                                                        onRetryHistory =
                                                            taskAccess.locate(session).let { location ->
                                                                {
                                                                    if (taskAccess.resolve(location) === session) {
                                                                        coldStartRestore.retryHistory(session)
                                                                    }
                                                                }
                                                            },
                                                        onRefreshUnavailableRoute = unavailableRouteRefresh,
                                                        onDeviceEngine = api.phone != null,
                                                        verifiedLiveReply = { liveTurn, parts ->
                                                            val bot = session.botProfile
                                                            val expectedOwner = bot?.let(wave2.libraryIndex::sourceOwner)
                                                            if (expectedOwner == null) {
                                                                null
                                                            } else {
                                                                artifactReconciler.buildVerifiedLiveReply(
                                                                    session = session,
                                                                    live = liveTurn,
                                                                    parts = parts,
                                                                    access = taskAccess,
                                                                    expectedOwner = expectedOwner,
                                                                )
                                                            }
                                                        },
                                                        onVerifyLiveReply = { _, verifiedRow ->
                                                            val bot = session.botProfile
                                                            val sid =
                                                                artifactReconciler.canonicalHistorySessionId(
                                                                    session,
                                                                    listOf(verifiedRow),
                                                                )
                                                            if (!bot.isNullOrBlank() &&
                                                                !sid.isNullOrBlank() &&
                                                                verifiedRow.serverId != null
                                                            ) {
                                                                val expectedHistory = session.historySessionId
                                                                val expectedEpoch = session.historyEpoch
                                                                val expectedOwner = wave2.libraryIndex.sourceOwner(bot)
                                                                val ambiguousRefreshed =
                                                                    java.util.concurrent.atomic
                                                                        .AtomicBoolean(false)
                                                                wave2.indexSessionMessages(
                                                                    bot,
                                                                    sid,
                                                                    session.displayTitle,
                                                                    listOf(verifiedRow),
                                                                    parity.receiveVerifiedTools(
                                                                        api,
                                                                        taskAccess,
                                                                        session,
                                                                        wave2.libraryIndex,
                                                                        live = true,
                                                                    ),
                                                                    onAmbiguousCallId = {
                                                                        if (ambiguousRefreshed.compareAndSet(false, true) &&
                                                                            state.current === session &&
                                                                            !isSessionDenied(session) &&
                                                                            session.historySessionId == expectedHistory &&
                                                                            session.historyEpoch == expectedEpoch &&
                                                                            wave2.libraryIndex.sourceOwner(bot) == expectedOwner
                                                                        ) {
                                                                            historyLoader.requestSessionHistory(session, force = true)
                                                                        }
                                                                    },
                                                                )
                                                            }
                                                        },
                                                        onTakeOver =
                                                            reviewedPromptTakeover(session, taskAccess) { turn ->
                                                                if (state.current === session &&
                                                                    session.live === turn &&
                                                                    canChat(session.botProfile) &&
                                                                    !isSessionDenied(session) &&
                                                                    session.hasVerifiedWritableSource(
                                                                        state.directory,
                                                                        sprint.routinesSnapshots,
                                                                        sprint.archivedEntries.values.flatten(),
                                                                        state.knownForkLinks,
                                                                    )
                                                                ) {
                                                                    if (session.observedPrompt(turn) != null) {
                                                                        turnCommands.observeDirectorySession(session)
                                                                        return@reviewedPromptTakeover
                                                                    }
                                                                    val route = taskAccess.routeEpoch
                                                                    val target = taskAccess.locate(session)
                                                                    val checkpoint = session.nativePending
                                                                    turnCommands.connectNative(
                                                                        session,
                                                                        turn,
                                                                        retrySubmission = false,
                                                                        allowTakeover = {
                                                                        target != null &&
                                                                            state.current === session &&
                                                                            session.nativePending === checkpoint &&
                                                                            route == taskAccess.routeEpoch &&
                                                                            taskAccess.maySubmit(target) &&
                                                                            taskAccess.actionable(target) === session &&
                                                                            session.hasVerifiedWritableSource(
                                                                                state.directory,
                                                                                sprint.routinesSnapshots,
                                                                                sprint.archivedEntries.values.flatten(),
                                                                                state.knownForkLinks,
                                                                            )
                                                                    })
                                                                } else {
                                                                    session.queueNotice = "当前无法接管。请先核对会话。"
                                                                }
                                                            },
                                                        onReviewRunning = { turn ->
                                                            if (taskAccess.locate(session) != null &&
                                                                session.live === turn &&
                                                                !turn.finished
                                                            ) {
                                                                val native = turn.native
                                                                if (native?.connection?.contract == NativeChatContract.SessionAuthority) {
                                                                    native.reviewStatus()
                                                                } else if (session.observedPrompt(turn) != null) {
                                                                    turnCommands.inspectInterrupted(session, turn, manual = true)
                                                                } else {
                                                                    coldStartRestore.retryHistory(session)
                                                                }
                                                            }
                                                        },
                                                        onTogglePart = { row, index ->
                                                            turnCommands.toggleTimelinePart(session, row, index)
                                                        },
                                                        onSettled = { turnCommands.commitTurn(session, it) },
                                                        groupTimeline =
                                                            currentRoom
                                                                ?.takeIf { canDisplayProfile(it.profile) && groups.canReadRoom(it) }
                                                                ?.let { room ->
                                                                    { area ->
                                                                        val canReadRoom =
                                                                            canDisplayProfile(room.profile) && groups.canReadRoom(room)
                                                                        HostedGroupTimeline(
                                                                            p,
                                                                            groups,
                                                                            room,
                                                                            area,
                                                                            workgroupStore = workgroupStore.takeIf { canReadRoom },
                                                                            readState = markers.takeIf { mayRead && canReadRoom },
                                                                            onShare = sharing?.open,
                                                                            onKeep =
                                                                                if (mayRead && canReadRoom && !minimal) {
                                                                                    { event, file ->
                                                                                        if (state.current === session &&
                                                                                            !accountLibrary.keepGroup(room, event, file)
                                                                                        ) {
                                                                                            state.hint = "暂时无法保留，请回到原消息重试"
                                                                                        }
                                                                                    }
                                                                                } else {
                                                                                    null
                                                                                },
                                                                            requestedAction =
                                                                                inboxState.requestedGroupAction?.takeIf {
                                                                                    it.room.key == room.key
                                                                                },
                                                                            onActionRevealed = { inboxState.clearGroupAction() },
                                                                            requestedEvent =
                                                                                inboxState.requestedGroupEvent?.takeIf {
                                                                                    it.roomKey ==
                                                                                        room.key
                                                                                },
                                                                            onEventRevealed = { inboxState.clearGroupEvent() },
                                                                            onOpenEvent = { source, eventId ->
                                                                                if (canDisplayProfile(source.profile) &&
                                                                                    groups.rooms.any { it.key == source.key }
                                                                                ) {
                                                                                    openGroup(source)
                                                                                    inboxState.requestGroupEvent(
                                                                                        GroupEventLocation(source.key, eventId),
                                                                                    )
                                                                                } else {
                                                                                    state.hint = "来源群已不可访问"
                                                                                }
                                                                            },
                                                                            avatars = profiles.avatars,
                                                                            onMemberApproval = ::openMemberApproval,
                                                                            onMention = {
                                                                                session.input =
                                                                                    groupMentionText(session.input, it)
                                                                            },
                                                                            onPrepareAssignment = { text ->
                                                                                canEditTarget(session) &&
                                                                                    session.appendToDraft(text)
                                                                            },
                                                                            input = session.input,
                                                                            sending = session.groupSending,
                                                                            sentRevision = session.groupSentRevision,
                                                                            canFollowUp = canReadRoom && canEditTarget(session),
                                                                            onWorkgroupProposal = { event, plan ->
                                                                                val source =
                                                                                    if (workgroupStore.stage(room)?.next == plan.stage &&
                                                                                        workgroupStore.project(room) == plan.project
                                                                                    ) {
                                                                                        "next:${room.key}:${plan.stage.wire}"
                                                                                    } else {
                                                                                        "group:${room.key}:${event.id}"
                                                                                    }
                                                                                showMeeting(
                                                                                    WorkgroupOrigin(
                                                                                        source,
                                                                                        room.profile,
                                                                                        room,
                                                                                        event,
                                                                                        excerpt =
                                                                                            event
                                                                                                .workgroupReply()
                                                                                                ?.readableText
                                                                                                .orEmpty(),
                                                                                    ),
                                                                                    plan,
                                                                                )
                                                                            },
                                                                            onResumeSend = { intent ->
                                                                                sendGroup(
                                                                                    session,
                                                                                    intent.text,
                                                                                    intent.files,
                                                                                    intent.consumeDraft,
                                                                                )
                                                                            },
                                                                            boundedState =
                                                                                if (canReadRoom) {
                                                                                    groups
                                                                                        .history(
                                                                                            room,
                                                                                        ).boundedState
                                                                                } else {
                                                                                    null
                                                                                },
                                                                            onContinueDiscussion =
                                                                                if (canReadRoom &&
                                                                                    groups.manageCapabilities(room).canContinue
                                                                                ) {
                                                                                    { eventId ->
                                                                                        try {
                                                                                            groups.continueDiscussion(
                                                                                                room,
                                                                                                expectedDiscussionEventId = eventId,
                                                                                            )
                                                                                            if (!state.logged ||
                                                                                                state.authGeneration != uiAuth
                                                                                            ) {
                                                                                                Result.failure(ApiException("登录状态已变化", 401))
                                                                                            } else {
                                                                                                Result.success(Unit)
                                                                                            }
                                                                                        } catch (cancelled: CancellationException) {
                                                                                            throw cancelled
                                                                                        } catch (error: Exception) {
                                                                                            if (error is ApiException &&
                                                                                                error.httpCode == 401
                                                                                            ) {
                                                                                                handle401(uiAuth)
                                                                                            }
                                                                                            Result.failure(error)
                                                                                        }
                                                                                    }
                                                                                } else {
                                                                                    null
                                                                                },
                                                                        )
                                                                    }
                                                                },
                                                        toolFullOutputs =
                                                            rememberToolFullOutputMap(
                                                                session.displayHistory,
                                                                session.live,
                                                                sprint.visibleToolOutput(session),
                                                            ),
                                                        onLoadToolFullOutput =
                                                            activeChatProfile?.takeIf { currentRoom == null }?.let { profile ->
                                                                val bound = TimelineLocation(session.key, null).boundTo(session)
                                                                val location = taskAccess.locate(session)
                                                                val read: (Part.Tool) -> Unit = { part ->
                                                                    if (state.current === session &&
                                                                        bound.belongsTo(session) &&
                                                                        taskAccess.resolve(location) === session
                                                                    ) {
                                                                        sprint.loadToolFullOutput(
                                                                            session,
                                                                            profile,
                                                                            part,
                                                                            uiAuth,
                                                                            ::handle401,
                                                                        )
                                                                    }
                                                                }
                                                                read
                                                            },
                                                        subagentRoster =
                                                            if (isPrivateAuthority) {
                                                                activeChatProfile
                                                                    .let(sprint.subagentRosters::get)
                                                                    .orEmpty()
                                                                    .filterNot {
                                                                        taskAccess.sessionHidden(
                                                                            activeChatProfile,
                                                                            it.sessionId,
                                                                        )
                                                                    }
                                                            } else {
                                                                emptyList()
                                                            },
                                                        teammateWaits =
                                                            if (isPrivateAuthority) {
                                                                activeChatProfile.let(sprint.teammateWaits::get).orEmpty()
                                                            } else {
                                                                emptyList()
                                                            },
                                                        onOpenTeammateTarget = { wait ->
                                                            openTeammateTarget(
                                                                wait = wait,
                                                                expectedAuth = uiAuth,
                                                                currentAuth = { state.authGeneration },
                                                                isLogged = { state.logged },
                                                                canChangeTab = ::canChangeTab,
                                                                canDisplayProfile = ::canDisplayProfile,
                                                                openBotDraft = { target, auth ->
                                                                    sessionNavigation.openBotDraft(target, auth)
                                                                },
                                                            )
                                                        },
                                                        messageAttachments = { msg -> sprint.messageAttachmentsFor(session, msg) },
                                                        canEditResend =
                                                            authoritativeHistoryCurrent &&
                                                                session.live?.finished != false,
                                                        onEditResend = rewindActions.onEditResend,
                                                        onUndoLastTurn = rewindActions.onUndoLastTurn,
                                                        canRegenerateLast =
                                                            authoritativeHistoryCurrent &&
                                                                session.live?.finished != false &&
                                                                findLastRewindableUserMessage(session.messages) != null,
                                                        regenerateBusy = sprint.regeneratingSessionKey == session.key,
                                                        onRegenerateLast = rewindActions.onRegenerateLast,
                                                        contextSummary = activeContextSummary,
                                                        onOpenContextUsage = openContextUsage,
                                                        sessionChoices = sessionChoices,
                                                        onOpenModelParameters = openModelParameters,
                                                        externalChannelLabel = externalChannelDisplayLabel(session.sourceChannel),
                                                        btwExchanges =
                                                            if (isPrivateAuthority) {
                                                                sprint.btwExchanges[session.key].orEmpty()
                                                            } else {
                                                                emptyList()
                                                            },
                                                        onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
                                                        slashCapabilities = chatSlashCaps,
                                                        commandAllowed = {
                                                            !minimal &&
                                                                chatOwnsKeyboard() &&
                                                                canEditTarget(session) &&
                                                                (if (currentRoom == null) showVerifiedHistory else showSessionHistory) &&
                                                                canChat(session.botProfile) &&
                                                                !attachmentIntake.isImporting(session) &&
                                                                taskAccess.routeEpoch == commandRoute &&
                                                                (
                                                                    taskAccess.actionable(reviewedTask) === session ||
                                                                        reviewedTask == null &&
                                                                        session.sessionId == null
                                                                )
                                                        },
                                                        onSlashCommand = { request ->
                                                            val issue = request.issue()

                                                            fun unavailable() {
                                                                session.queueNotice = "当前会话暂不支持这项操作。原稿已保留。"
                                                            }
                                                            if (issue != null) {
                                                                session.queueNotice = issue
                                                            } else {
                                                                when (request.id) {
                                                                    SlashCommandId.New -> request.open { newChat() }
                                                                    SlashCommandId.Stop -> chooseCommandStop(request.draft.input)
                                                                    SlashCommandId.Compact, SlashCommandId.Fast ->
                                                                        reviewSessionControl(request.id, request)
                                                                    SlashCommandId.Journey ->
                                                                        request.open {
                                                                            parity.openRoute(
                                                                                ParityRoute.StarMap,
                                                                            )
                                                                        }
                                                                    SlashCommandId.Agents ->
                                                                        request.open {
                                                                            when {
                                                                                sidePanel?.showTasks() == true -> Unit
                                                                                wave2.splitState.activePane != null &&
                                                                                    SplitSecondaryPane.SUBAGENT in availableSplitPanes ->
                                                                                    wave2.selectSplitPane(
                                                                                        SplitSecondaryPane.SUBAGENT,
                                                                                        availableSplitPanes,
                                                                                    )
                                                                                else -> parity.openRoute(ParityRoute.CommandCenter)
                                                                            }
                                                                        }
                                                                    SlashCommandId.Title -> {
                                                                        if (!topBarActions.openTitleRename(request) {
                                                                                !minimal &&
                                                                                    chatOwnsKeyboard() &&
                                                                                    canEditTarget(session) &&
                                                                                    !attachmentIntake.isImporting(session) &&
                                                                                    taskAccess.actionable(reviewedTask) === session
                                                                            }
                                                                        ) {
                                                                            session.queueNotice = "请先刷新对话列表，核对当前会话。"
                                                                        }
                                                                    }
                                                                    SlashCommandId.Save ->
                                                                        request.open {
                                                                            transcriptRequest =
                                                                                TranscriptRequest(TranscriptTool.Share)
                                                                        }
                                                                    SlashCommandId.Rollback ->
                                                                        request.open {
                                                                            parity.openRoute(
                                                                                ParityRoute.VaultAndConfig(VaultConfigTab.CHECKPOINTS),
                                                                            )
                                                                        }
                                                                    SlashCommandId.Palette ->
                                                                        request.open {
                                                                            parity.commandPaletteController.open()
                                                                        }
                                                                    else -> unavailable()
                                                                }
                                                            }
                                                        },
                                                        pendingRewindRecovery = pendingRewrite,
                                                        onRestorePendingRewind = rewindActions.onRestorePendingRewind,
                                                        onCheckPendingRewindProgress = rewindActions.onCheckPendingRewindProgress,
                                                        onBringBackPendingRewindDraft = rewindActions.onBringBackPendingRewindDraft,
                                                        onDismissPendingRewind = rewindActions.onDismissPendingRewind,
                                                        serverQueue =
                                                            inlineGoalQueue.serverQueueControls(
                                                                unconfirmed =
                                                                    isPrivateAuthority &&
                                                                        sprint.serverQueueUnconfirmed[session.key] == true,
                                                                resuming = sprint.serverQueueResuming[session.key] == true,
                                                                error = sprint.serverQueueError[session.key],
                                                            ),
                                                        detachedHold = inlineGoalQueue.detachedHoldControls(),
                                                        goalStrip = inlineGoalQueue.goalStripControls(),
                                                        moaProgress = wave2.moaProgressBySession[session.key] ?: MoaTurnProgress(),
                                                        moaReferencesByRowId = wave2.moaReferencesBySession[session.key].orEmpty(),
                                                        moaAggregatorByRowId = wave2.moaAggregatorBySession[session.key].orEmpty(),
                                                        reactionsByRowId = wave2.visibleReactions(session),
                                                        pendingReactionByRowId = wave2.pendingReactionBySession[session.key].orEmpty(),
                                                        allowReactions =
                                                            isPrivateAuthority && session.sessionId != null && !session.directoryViewOnly,
                                                        onToggleReaction =
                                                            if (isPrivateAuthority && session.sessionId != null) {
                                                                val owner = TimelineLocation(session.key, null).boundTo(session)
                                                                val location = taskAccess.locate(session)
                                                                val shown = wave2.visibleReactions(session)
                                                                val react: (Long, String?) -> Unit = { rowId, emoji ->
                                                                    wave2.toggleMessageReaction(
                                                                        session,
                                                                        activeChatProfile,
                                                                        rowId,
                                                                        emoji,
                                                                        uiAuth,
                                                                        ::handle401,
                                                                        shown[rowId].orEmpty(),
                                                                    ) {
                                                                        state.current === session &&
                                                                            owner.belongsTo(session) &&
                                                                            taskAccess.actionable(location) === session
                                                                    }
                                                                }
                                                                react
                                                            } else {
                                                                null
                                                            },
                                                        backgroundTasks =
                                                            if (isPrivateAuthority) {
                                                                wave2.backgroundTasksBySession[session.key].orEmpty()
                                                            } else {
                                                                emptyList()
                                                            },
                                                        onDismissBackgroundTask = { taskId ->
                                                            wave2.dismissBackgroundTask(session.key, taskId)
                                                        },
                                                        onConfirmWorkflowTurn =
                                                            if (isPrivateAuthority && session.sessionId != null) {
                                                                { review ->
                                                                    state.current === session &&
                                                                        state.authGeneration == uiAuth &&
                                                                        session.botProfile == activeChatProfile &&
                                                                        !isSessionDenied(session) &&
                                                                        !historyLoader.crossesForkBoundary(session) &&
                                                                        turnCommands.startNative(
                                                                            session,
                                                                            review.prompt,
                                                                            review.id,
                                                                            attachments = emptyList(),
                                                                            consumeDraft = false,
                                                                            displayText = review.display,
                                                                        )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onLoadHandoff =
                                                            if (handoffProfile != null) {
                                                                { request ->
                                                                    wave2.loadHandoffPlatforms(
                                                                        session,
                                                                        handoffProfile,
                                                                        uiAuth,
                                                                        request.draft::current,
                                                                        ::handle401,
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        handoffBusy = wave2.handoffBusyBySession[session.key] == true,
                                                        handoffError = wave2.handoffErrorBySession[session.key],
                                                        onConfirmHandoff =
                                                            if (handoffProfile != null) {
                                                                { platform, configured, request, queued ->
                                                                    wave2.confirmHandoff(
                                                                        session,
                                                                        handoffProfile,
                                                                        platform,
                                                                        uiAuth,
                                                                        ::handle401,
                                                                        configured = configured,
                                                                        allowed = request.draft::current,
                                                                        onSuccess = {
                                                                            if (request.draft.current()) {
                                                                                session.queueNotice = "转交请求已受理。请在接收平台核对结果。"
                                                                                queued()
                                                                            }
                                                                        },
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        availableHeight = chatHeight,
                                                        onComposerFocusChanged = wave2::onComposerFocusChanged,
                                                        keyboardOwnerCurrent = {
                                                            state.logged &&
                                                                state.authGeneration == uiAuth &&
                                                                state.current === session &&
                                                                navigation.page == HomePage.Chat &&
                                                                workspace == null &&
                                                                canEditTarget(session)
                                                        },
                                                        keyboardSubmissionAllowed = {
                                                            chatOwnsKeyboard() &&
                                                                canEditTarget(session) &&
                                                                canChat(session.botProfile) &&
                                                                taskAccess.resolve(keyboardOwner, sameTurn = true) === session &&
                                                                !session.stale &&
                                                                currentRoom?.let(groups::canReadRoom) != false
                                                        },
                                                        voiceAction = startVoiceForCurrentSession,
                                                        voiceState = wave2.voiceState,
                                                        onCancelVoiceRecording = wave2::cancelVoiceRecording,
                                                        onFinishVoiceRecording = wave2::finishVoiceRecording,
                                                        onRetryVoiceTranscribe = wave2::retryVoiceTranscribe,
                                                        onDiscardVoiceFailed = wave2::discardVoiceFailed,
                                                        mentionCandidates = mentionCandidates,
                                                        linkPreviews = linkPreviews,
                                                        onOpenBranches = {
                                                            if (forkContext != null) {
                                                                forkCoordinator.showForkComparison()
                                                            } else {
                                                                parity.openChatOverlay(ParityChatOverlay.BranchSwitcher)
                                                            }
                                                        },
                                                        onOpenTimelineSheet = {
                                                            parity.commandPaletteController.open(
                                                                initialQuestionFilter = TopSearchQuestionFilter.QuestionsOnly,
                                                            )
                                                        },
                                                        onTimelineJumpToNode = { node -> revealQuestion(timelineReading.locate(node)) },
                                                        timelineRemoteEntries = timelineReading.index?.entries.orEmpty(),
                                                        timelineBookmarkedIds = timelineReading.bookmarks,
                                                        questionsOnlyReadingMode = timelineReading.navigator.questionsOnlyReadingMode,
                                                        onExitQuestionsOnly = {
                                                            timelineReading.navigator.questionsOnlyReadingMode = false
                                                        },
                                                        onBranchWithDraft =
                                                            if (authoritativeHistoryCurrent) {
                                                                forkCoordinator::startFork
                                                            } else {
                                                                null
                                                            },
                                                        statusBarConfig = parity.activeChatStatusBarConfig,
                                                        liveMetrics = activeChatLiveMetrics,
                                                        onOpenAnalytics = { parity.openRoute(ParityRoute.Analytics) },
                                                        compactingContext = sprint.compactingSessionKey == session.key,
                                                    )
                                                }
                                            }
                                            if (activeChatProfile != null &&
                                                sessionChoices?.confirmation != null &&
                                                choices.parameterMenu == SessionMenu.Models
                                            ) {
                                                SessionModelConfirmation(
                                                    state = sessionChoices.state,
                                                    pendingConfirmation = sessionChoices.confirmation,
                                                    onConfirmModelSwitch = { confirmation ->
                                                        sprint.confirmSessionModel(
                                                            session,
                                                            activeChatProfile,
                                                            confirmation,
                                                            uiAuth,
                                                            ::handle401,
                                                        )
                                                    },
                                                    onDismissConfirmation = {
                                                        sprint.clearPendingModelConfirm()
                                                        choices.dismissParameterMenu()
                                                    },
                                                )
                                            }
                                            if (sprint.contextSessionKey == session.key && activeContextSummary != null && !minimal) {
                                                ContextUsageDialog(
                                                    summary = activeContextSummary,
                                                    onDismiss = { sprint.contextSessionKey = null },
                                                )
                                            }
                                        }
                                        val dropdownTimelineEntries = timelineReading.index?.entries.orEmpty()
                                        val dropdownTimelineVisible = if (timelineReading.current()) session.displayHistory else emptyList()
                                        val dropdownTimelineBookmarks = timelineReading.bookmarks
                                        val dropdownTimelineNodes =
                                            remember(dropdownTimelineVisible, dropdownTimelineBookmarks, dropdownTimelineEntries) {
                                                if (dropdownTimelineVisible.isEmpty() && dropdownTimelineEntries.isEmpty()) {
                                                    emptyList()
                                                } else {
                                                    mergeTimelineWithServerIndex(
                                                        deriveLoadedTimelineNodes(dropdownTimelineVisible, dropdownTimelineBookmarks),
                                                        dropdownTimelineEntries,
                                                        dropdownTimelineBookmarks,
                                                    )
                                                }
                                            }
                                        TopSearchDropdownPanel(
                                            controller = parity.commandPaletteController,
                                            onSearchHistory = { query ->
                                                val allowed =
                                                    taskAccess.active &&
                                                        !minimal &&
                                                        scheduleNavigation.canLeaveWorkspace() &&
                                                        scheduleNavigation.canLeavePane()
                                                if (allowed) {
                                                    searchState.requestHistorySearch(
                                                        request = HistorySearchRequest(query, searchHost.sessionQuery),
                                                        origin =
                                                            if (navigation.page != HomePage.Search) {
                                                                navigation.captureOrigin(state.current)
                                                            } else {
                                                                null
                                                            },
                                                    )
                                                    workspace = null
                                                    navigation.page = HomePage.Search
                                                    scope.launch { drawer.snapTo(DrawerValue.Closed) }
                                                }
                                                allowed
                                            },
                                            scopeLabel =
                                                if (profiles.directoryVerified) {
                                                    "搜索本机已加载的对话、提问和功能"
                                                } else {
                                                    "离线 · 仅搜本机已加载内容"
                                                },
                                            timelineNodes = dropdownTimelineNodes,
                                            questionsOnlyReadingMode = timelineReading.navigator.questionsOnlyReadingMode,
                                            onToggleQuestionsOnly = { enabled ->
                                                if (timelineReading.current()) timelineReading.navigator.questionsOnlyReadingMode = enabled
                                            },
                                            onJumpToTimelineNode = { node ->
                                                parity.commandPaletteController.close()
                                                revealQuestion(timelineReading.locate(node))
                                            },
                                            onToggleTimelineBookmark = timelineReading::toggle,
                                        )
                                    }
                        }
                    }
                }
            }
            ArchiveUndoBar(
                archives,
                shelves,
                session,
                visible = !minimal && workspace == null && !inboxState.showResults && inboxState.openResult == null,
                list = navigation.page != HomePage.Chat || drawer.currentValue == DrawerValue.Open,
                botLabels = profiles.summaries.mapValues { (k, v) -> v.label.ifBlank { k } },
            )
        } else {
            return@WorkspaceShell
        }

        CollaborationOverlaysHost(
            groupState = groupWorkgroup,
            api = api,
            appState = state,
            profiles = profiles,
            groups = groups,
            workgroupStore = workgroupStore,
            workspaces = workspaces,
            taskAccess = taskAccess,
            chatContracts = chatContracts,
            minimal = minimal,
            session = session,
            canEditTarget = ::canEditTarget,
            roomSlot = ::roomSlot,
            isSessionDenied = ::isSessionDenied,
            startReviewNative = { reviewer, question, key, files, delivery, onOutcome ->
                turnCommands.startNative(
                    reviewer,
                    question,
                    key,
                    attachments = files,
                    consumeDraft = false,
                    reviewDelivery = delivery,
                    onAdmissionOutcome = onOutcome,
                )
            },
            openWorkspaceSession = { id, profile -> openWorkspaceSession(id, profile = profile) },
            revealDestinationChat = ::revealDestinationChat,
            onUnauthorized = ::handle401,
        )
        WorkgroupInviteHost(
            groupState = groupWorkgroup,
            meetingController = meetingController,
            appState = state,
            palette = p,
            groups = groups,
            profiles = profiles,
            workgroupStore = workgroupStore,
            attachmentStore = attachmentStore,
            preferredMember = session.botProfile ?: primaryBot,
            currentRoomSlot = { roomSlot(state.current) },
            canDisplayProfile = ::canDisplayProfile,
        )
        CurrentGroupRoomSheetsHost(
            groupState = groupWorkgroup,
            appState = state,
            palette = p,
            session = session,
            currentRoom = currentRoom,
            profiles = profiles,
            groups = groups,
            groupPeers = groupPeers,
            memberApprovalState = memberApprovalState,
            approvalActive = approvalActive,
            canDisplayProfile = ::canDisplayProfile,
            openMemberApproval = ::openMemberApproval,
            onNewChat = ::newChat,
            onUnauthorized = ::handle401,
        )
        DetachedSearchMatchOverlay(
            match = searchState.detachedSearchMatch,
            currentMatch = { searchState.detachedSearchMatch },
            canDisplayProfile = ::canDisplayProfile,
            currentSearchInvalidationEpoch = searchState::currentSearchInvalidationEpoch,
            onDismissIfCurrent = searchState::dismissDetachedIfCurrent,
        )
        if (state.logged) {
            RootWorkspaceLayerHost(
                navigation = navigation,
                scheduleNavigation = scheduleNavigation,
                parity = parity,
                forkChildKeys = currentForkChildKeys(forkLinks),
                agentDistributionClient = agentDistributionClient,
                botProfileClient = botProfileClient,
                subagentControlClient = subagentControlClient,
                agentActions = resultCoordinator.agentActions,
                approvalJobSelections = approvalJobSelections,
                canDisplayProfile = ::canDisplayProfile,
                homeState = homeState,
                directoryContent = directoryContent,
                settingsContent = { page ->
                    RootSettingsWorkspacePage(
                        page = page,
                        pageAuth = state.authGeneration,
                        api = api,
                        accountKey = accountKey,
                        isLogged = { state.logged },
                        authGeneration = { state.authGeneration },
                        navigation = navigation,
                        sessionNavigation = sessionNavigation,
                        taskAccess = taskAccess,
                        profiles = profiles,
                        sprint = sprint,
                        wave2 = wave2,
                        botPreferences = botPreferences,
                        displaySettings = displaySettings,
                        themePreferences = activity.themePreferences,
                        localSearch = localSearch,
                        workspaces = workspaces,
                        directoryPolling = directoryPolling,
                        mobileGrantStore = parity.mobileGrantStore,
                        mobileCoordinator = parity.mobileCoordinator,
                        onOpenModule = parity::openRoute,
                        onSearch = { parity.commandPaletteController.open() },
                        dashboard = activity.dashboard,
                        dashboardAccount = dashboardAccount,
                        loginTabs = activity.loginTabs,
                        savedLogins = savedLogins,
                        accountSwitch = accountSwitch,
                        connectionStatus = connectionState.connectionStatus,
                        onLeaveWorkspace = ::leaveWorkspace,
                        onSwitchServer = onSwitchServer,
                        onClaimLegacy = onClaimLegacy,
                        onSignOut = ::endSession,
                        botCreator = botCreator,
                        chatConnections = chatConnections,
                        chatContracts = chatContracts,
                        capabilitySnapshots = capabilitySnapshots,
                        networkRevision = networkRevision,
                        creationModels = ::creationModels,
                        refreshCapabilities = { target, details, manual, skillsChanged ->
                            refreshCapabilities(target, details, manual, skillsChanged)
                        },
                        onUnauthorized = ::handle401,
                        settingsHomeScroll = settingsHomeScroll,
                        primaryBot = primaryBot,
                        accountInfo = connectionState.accountInfo,
                        minimal = minimal,
                        usageMode = usageMode,
                        onChangeMode = { changeMode(it) },
                    )
                },
                libraryContent = { page ->
                    RootLibraryWorkspacePage(
                        page = page,
                        taskAccess = taskAccess,
                        accountLibrary = accountLibrary,
                        libraryActions = libraryActions,
                        navigation = navigation,
                        wave2 = wave2,
                        directoryPolling = directoryPolling,
                        manualRefreshing = state.directory.manualRefreshing,
                        homeState = homeState,
                    )
                },
                scheduleContent = { page ->
                    val hostedGroupTargets =
                        groups.rooms
                            .filter { it.created && canDisplayProfile(it.profile) && groups.canReadRoom(it) }
                            .map { CronRoomDeliveryOption(roomId = it.id, hostProfile = it.profile, roomName = it.name) }
                    RootScheduleWorkspacePage(
                        page = page,
                        pageAuth = state.authGeneration,
                        api = api,
                        navigation = navigation,
                        scheduleNavigation = scheduleNavigation,
                        taskAccess = taskAccess,
                        profiles = profiles,
                        sprint = sprint,
                        workspaces = workspaces,
                        verifiedRoutes = verifiedRoutes,
                        hostedGroupTargets = hostedGroupTargets,
                        scheduledDrafts = scheduledDrafts,
                        openScheduledInquiry = forkCoordinator::openScheduledInquiry,
                        onUnauthorized = ::handle401,
                    )
                },
                plansContent = { page ->
                    RootPlansWorkspacePage(
                        page = page,
                        pageAuth = state.authGeneration,
                        api = api,
                        authGeneration = { state.authGeneration },
                        workScope = state.appScope,
                        navigation = navigation,
                        sessionNavigation = sessionNavigation,
                        workspaces = workspaces,
                        localSearch = localSearch,
                        planSubmitter = planSubmitter,
                        branchPrefs = ::branchPrefs,
                        onUnauthorized = ::handle401,
                    )
                },
            )
        }
        RootTransferDestinationOverlay(
            state = state,
            profiles = profiles,
            sprint = sprint,
            wave2 = wave2,
            groups = groups,
            sessionNavigation = sessionNavigation,
            scheduleNavigation = scheduleNavigation,
            taskAccess = taskAccess,
            libraryActions = libraryActions,
            botPreferences = botPreferences,
            persistence = persistence,
            attachmentStore = attachmentStore,
            attachmentIntake = attachmentIntake,
            sharedContent = sharedContent,
            currentAssistDraft = { activity.assistDraft },
            clearAssistDraft = { activity.assistDraft = null },
            currentPendingLibraryDraft = { pendingLibraryDraft },
            clearPendingLibraryDraft = { pendingLibraryDraft = null },
            showFirstQuestion = showQuestionPicker(),
            postponeFirstQuestion = { chooseQuestion = false },
            currentRoom = currentRoom,
            isSameDashboardAccount = {
                dashboardAccount == null || activity.dashboard.account === dashboardAccount
            },
            canReadAssistPage = {
                dashboardAccount == null ||
                    (activity.dashboard.account === dashboardAccount && PhoneAssist.policy(activity).canRead)
            },
            shareAccountLabel = ::shareAccountLabel,
            canEditTarget = ::canEditTarget,
            canListSessions = ::canListSessions,
            isSessionDenied = ::isSessionDenied,
            roomSlot = ::roomSlot,
            privateDraftRecipient = resultCoordinator::privateDraftRecipient,
            nextRoute = ::nextRoute,
            setNextProfile = { nextProfile = it },
            revealDestinationChat = ::revealDestinationChat,
            minimal = minimal,
        )
        val paletteRouter =
            RootPaletteRecordRouter(
                state = state,
                navigation = navigation,
                sessionNavigation = sessionNavigation,
                scheduleNavigation = scheduleNavigation,
                taskAccess = taskAccess,
                sprint = sprint,
                wave2 = wave2,
                groups = groups,
                parity = parity,
                workspaces = workspaces,
                accountLibrary = accountLibrary,
                botPreferences = botPreferences,
                persistence = persistence,
                directoryRouter = directoryRouter,
                attachmentIntake = attachmentIntake,
                canListSessions = ::canListSessions,
                canEditTarget = ::canEditTarget,
                isSessionDenied = ::isSessionDenied,
                privateDraftRecipient = resultCoordinator::privateDraftRecipient,
                localSnapshot = ::localSnapshot,
                setNextProfile = { nextProfile = it },
                revealDestinationChat = ::revealDestinationChat,
                minimal = minimal,
                paletteCatalog = { paletteCatalog },
                onRequestedProject = { requestedProject = it },
                onPaletteConversation = { paletteConversation = it },
            )

        fun placePrivateDraft(
            recipient: PrivateDraftRecipient,
            prompt: String,
            attachments: List<ComposerAttachment> = emptyList(),
        ): Boolean = paletteRouter.placePrivateDraft(recipient, prompt, attachments)

        RootUpdateSheetOverlay(updatePanel)
        val parityBot = state.current.botProfile?.takeIf(::canDisplayProfile) ?: primaryBot ?: "default"
        val parityBotLabel = profiles.summaries[parityBot]?.label?.takeIf(String::isNotBlank) ?: parityBot
        val parityAuthBots =
            verifiedRoutes.map { prof ->
                val label = profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                prof to label
            }
        val parityWorkgroups =
            groups.rooms.filter { canDisplayProfile(it.profile) && groups.canReadRoom(it) }
        val parityCurrentModel =
            sprint.sessionParameters[state.current.key]?.model?.ifBlank { null }
                ?: sprint.modelCatalogFor(parityBot)?.currentModel?.ifBlank { null }
        PhoneGrantLifecycleHost(
            api = api,
            grantStore = parity.mobileGrantStore,
            coordinator = parity.mobileCoordinator,
            dashboardAccount = dashboardAccount,
            activeGrantBot = parityBot,
            activeGrantBotLabel = parityBotLabel,
            logged = state.logged,
            authGeneration = state.authGeneration,
            gatewayAuthGeneration = api.nativeGateway.authenticationGeneration,
            currentSessionBotProfile = state.current.botProfile,
            currentSessionId = state.current.sessionId,
            currentTaskId =
                state.current.live
                    ?.startedAt
                    ?.toString(),
        )
        val localAgentProgressRuns by
            remember(state, taskAccess, sprint, profiles, verifiedRoutes, accountKey, api.origin) {
                derivedStateOf(structuralEqualityPolicy()) {
                    val botLabels =
                        verifiedRoutes.associateWith { prof ->
                            profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                        }
                    val allowedProfiles =
                        filterAuthorizedProgressProfiles(
                            profiles = verifiedRoutes,
                            isDirectoryDenied = { prof ->
                                !canDisplayBotProfile(
                                    prof,
                                    profiles.directory,
                                    profiles.directoryVerified,
                                    profiles.directoryDenied,
                                ) ||
                                    sprint.isDirectoryDenied(prof)
                            },
                        )
                    collectLocalAgentRunProgress(
                        sessions = (state.sessions.values + state.composer).distinctBy { it.key },
                        allowedProfiles = allowedProfiles,
                        activeServerOrigin = normalizeProgressOrigin(api.origin.toString()),
                        activeAccountId = accountKey,
                        botLabels = botLabels,
                        locateSession = taskAccess::locate,
                        isSessionDenied = ::isSessionDenied,
                    )
                }
            }
        ParityRootOverlaysHost(
            parity = parity,
            localAgentRuns = localAgentProgressRuns,
            suppressCommandPaletteOverlay = (navigation.page == HomePage.Chat && workspace == null),
            agentActions = resultCoordinator.agentActions,
            api = api,
            accountKey = accountKey,
            dashboardAccount = dashboardAccount,
            activeAccountIdentity = dashboardAccount?.storage?.identity ?: accountKey,
            activeProfile = parityBot,
            activeProfileLabel = parityBotLabel,
            authorizedBots = parityAuthBots,
            avatars = profiles.avatars,
            session = state.current,
            inputHistory = inputHistoryFor(state.current),
            addKanbanQuote = ::addKanbanQuote,
            addPreparedText = { target, text ->
                navigation.appendPreparedDraft(target, state.current, text, ::canEditTarget, ::revealDestinationChat)
            },
            profiles = profiles,
            templates = templates,
            templateRouting =
                TemplateRouting(
                    paletteRouter::templateSource,
                    resultCoordinator::privateDraftRecipient,
                    paletteRouter::placePrivateDraft,
                ),
            attachments = attachmentStore,
            sprint = sprint,
            wave2 = wave2,
            localeManager = activity.localeManager,
            themeLibrary = activity.themeLibrary,
            themePreferences = activity.themePreferences,
            directorySessions = state.directory.sessions(),
            batchAccess = batchAccess,
            commandCenterSnapshot = resultAccess.taskSnapshot,
            uiAuth = state.authGeneration,
            online = profiles.directoryVerified,
            workgroupRooms = parityWorkgroups,
            projects = paletteCatalog?.entries.orEmpty(),
            workspaces = workspaces,
            onRefreshPalette = { profile, includeProjects ->
                if (includeProjects) paletteCatalog?.refresh()
                refreshCapabilities(profile, includeDetails = true, manual = true, includeMemory = false)
            },
            onOpenManagementPage = { page, owner ->
                val model = page == "bot"
                workspace =
                    HermesWorkspace.Settings(
                        owner?.profile ?: parityBot,
                        openBot = model,
                        requestedOwner = owner,
                        requestedField = if (model) BotProfileField.Model else null,
                    )
                navigation.managementPage.value = page
            },
            onSearchHistory = { query ->
                val allowed =
                    taskAccess.active &&
                        !minimal &&
                        scheduleNavigation.canLeaveWorkspace() &&
                        scheduleNavigation.canLeavePane()
                if (allowed) {
                    searchState.requestHistorySearch(
                        request = HistorySearchRequest(query, searchHost.sessionQuery),
                        origin =
                            if (navigation.page != HomePage.Search) {
                                navigation.captureOrigin(state.current)
                            } else {
                                null
                            },
                    )
                    workspace = null
                    navigation.page = HomePage.Search
                    scope.launch { drawer.snapTo(DrawerValue.Closed) }
                }
                allowed
            },
            onOpenPaletteRecord = paletteRouter::openPaletteRecord,
            onPaletteDraft = draft@{ actor, selectBot ->
                if (!taskAccess.retains(actor) || !scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
                    return@draft "目标已变化。请先完成当前操作。"
                }
                val profile = actor.profile
                val recipient = resultCoordinator.privateDraftRecipient(profile) ?: return@draft "请先处理该 Bot 的工作组草稿或检查权限。"
                if (selectBot) {
                    if (!canChat(profile)) return@draft "请先连接实例并刷新 Bot 列表。"
                    openBotDraft(profile, actor.login)
                } else {
                    val target =
                        state.preparePrivateDraft(profile, recipient.binding.slot) {
                            resultCoordinator.privateDraftRecipient(profile) == recipient
                        } ?: return@draft "无法打开原草稿。请重新选择。"
                    state.openComposer()
                    if (state.current !== target) return@draft CHANGED_ROUTE_OWNER
                    persistence.persist()
                    revealDestinationChat()
                }
                if (state.current === state.composer && state.current.botProfile == profile) null else CHANGED_ROUTE_OWNER
            },
            onInsertQuickCommand = quick@{ location, command ->
                val target = taskAccess.resolve(location) ?: return@quick "对话已变化。请重新选择。"
                val caps = parity.chatCommands
                val spec = caps?.let { typedSlashCommand(command.command, it) }
                if (!command.insertOnly ||
                    spec == null ||
                    spec.id != command.slashId ||
                    spec.issue != null ||
                    target !== state.current ||
                    !canEditTarget(target) ||
                    target.input.isNotEmpty() ||
                    target.draftAttachments.isNotEmpty() ||
                    target.rewrite != null ||
                    navigation.page != HomePage.Chat ||
                    !scheduleNavigation.canLeaveWorkspace() ||
                    !scheduleNavigation.canLeavePane()
                ) {
                    return@quick spec?.issueText ?: "请先处理当前草稿，再填入命令。"
                }
                if (!target.addPreparedDraft(spec.command, emptyList(), 0)) return@quick "未能保存草稿。请检查存储后重试。"
                revealDestinationChat()
                null
            },
            capabilitySnapshots = capabilitySnapshots,
            libraryArtifacts = accountLibrary.visible,
            currentModelLabel = parityCurrentModel,
            taskAccess = taskAccess,
            taskTools = subagentControlClient,
            onTaskAction = action@{ action ->
                val item = action.item
                val source = item.source
                val owner = source.owner ?: return@action
                val sid = source.sessionId
                if (!taskAccess.retains(owner, sid?.takeIf(String::isNotBlank)) ||
                    owner.profile != source.profile ||
                    source.location != null &&
                    taskAccess.resolve(source.location, true) == null
                ) {
                    return@action
                }
                when (action) {
                    is CommandCenterAction.OpenArtifacts -> resultCoordinator.reviewTask(item, showArtifacts = true)
                    is CommandCenterAction.ContinueTask, is CommandCenterAction.ModifyTask -> {
                        if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) return@action
                        val sessionTarget = taskAccess.resolve(source.location, true)
                        val scheduled = source.schedule
                        val opened =
                            when {
                                source.result != null ->
                                    resultCoordinator.openResultDiscussion(
                                        source.result,
                                        resultAccess.resultAuth,
                                        source.result,
                                        resultAccess.resultEpoch,
                                        null,
                                    )
                                sessionTarget != null ->
                                    openLocalEntry(
                                        ConversationReads.Entry(sessionTarget, localSnapshot(sessionTarget)),
                                    )
                                sid.isNullOrBlank() || source.location != null -> false
                                scheduled != null &&
                                    (scheduled.running || !sprint.routinesInbox.canContinue(source.profile, sid)) -> false
                                else ->
                                    openWorkspaceSession(
                                        sid,
                                        profile = source.profile,
                                        sourceHint = if (scheduled == null) null else "cron",
                                        allowRoutineContinuation = scheduled != null,
                                    ) { exact, directory ->
                                        taskAccess.retains(owner, sid) &&
                                            exact.botProfile == source.profile &&
                                            !isSessionDenied(exact) &&
                                            !exact.previewUnavailable &&
                                            directory?.allKnownKeys()?.none {
                                                taskAccess.sessionHidden(source.profile, it)
                                            } != false
                                    }
                            }
                        if (opened) parity.activeRoute = null else state.hint = "未能打开原任务。请刷新后重试。"
                    }
                    else -> source.result?.let(resultCoordinator::showResultDetails) ?: resultCoordinator.reviewTask(item)
                }
            },
            webDraft = webDraft,
            onUseExample = use@{ destination, text ->
                if (!state.logged || parity.activeRoute != ParityRoute.OnboardingReplay) {
                    return@use R.string.parity_guide_sign_in_changed
                }
                val current = state.current
                val profile = current.botProfile ?: profiles.directory?.defaultProfile
                val grant = profile?.takeIf(profiles::canStartChat)?.let(profiles::avatarGrant)
                val editable = canEditTarget(current) && !crossesForkBoundary(current)
                destination.rejection(current, state.authGeneration, profile.orEmpty(), grant, editable)?.let { return@use it }
                if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
                    return@use R.string.parity_guide_pending_edit
                }
                if (!current.appendToDraft(text)) return@use R.string.parity_guide_save_draft
                revealDestinationChat()
                null
            },
            onOpenSession = { prof, sid ->
                val owner = taskAccess.owner(prof)
                if (owner == null ||
                    !taskAccess.retains(owner, sid) ||
                    !openWorkspaceSession(id = sid, profile = prof) { target, _ ->
                        target.botProfile == prof && taskAccess.retains(owner, sid) && !isSessionDenied(target)
                    }
                ) {
                    state.hint = "无法打开原对话。请检查权限或刷新列表。"
                }
            },
            onStopTurn = stopTask@{ location ->
                val target = taskAccess.actionable(location)
                val turn = target?.live
                if (target == null || turn == null || !target.canRequestStop(turn)) {
                    return@stopTask TaskReceipt.Refused("任务已变化。请重新核对。")
                }
                val localOnly = target.stillBeforeSubmission(turn)
                stop(target, turn)
                val pending = target.feedback.pendingStop()
                when {
                    pending?.stopDispatched == true -> TaskReceipt.Acknowledged(pending.text)
                    pending != null -> TaskReceipt.Unconfirmed(pending.text)
                    localOnly && target.live !== turn && target.nativePending == null -> TaskReceipt.Completed("已取消本机发送。")
                    else -> TaskReceipt.Unconfirmed("尚未确认任务状态。请核对原会话。")
                }
            },
            timelineReading = timelineReading,
            onJumpToTimelineRow = ::revealQuestion,
            onSearchInConversation = { query ->
                if (query.isNotBlank() && timelineReading.current()) {
                    transcriptRequest = TranscriptRequest(TranscriptTool.Search, initialQuery = query)
                }
            },
            onExecuteBranchFromMessage = forkCoordinator::startFork,
            onPaste = { target -> attachmentIntake.pasteClipboard(ctx, target) },
            interjectionScreen = { request, dismiss ->
                TaskInterjectionHost(
                    request,
                    taskAccess,
                    state,
                    writable = { target ->
                        canChat(target.botProfile) &&
                            canEditTarget(target) &&
                            target.hasVerifiedWritableSource(
                                state.directory,
                                sprint.routinesSnapshots,
                                sprint.archivedEntries.values.flatten(),
                                state.knownForkLinks,
                            )
                    },
                    dismiss = dismiss,
                )
            },
            queueScreen = { dismiss ->
                QueueWorkspace(
                    api = api,
                    access = taskAccess,
                    session = state.current,
                    sprint = sprint,
                    prefs = prefs,
                    contract = chatContracts[parityBot],
                    onUnauthorized = ::handle401,
                    dismiss = dismiss,
                    onAction = { request ->
                        request.dispatch(state, taskAccess, sprint, turnCommands::commitTurn) { target, item, selected, onResult ->
                            turnCommands.dispatchQueued(
                                s = target,
                                item = item,
                                singleEntry = selected,
                                onAdmissionOutcome = onResult,
                            )
                        }
                    },
                )
            },
            onRunScheduled = scheduled@{ ticket, task ->
                val scheduler = parity.errorRecoveryController.scheduler
                val target = taskAccess.actionable(ticket.target)
                val turn = target?.live
                if (target == null ||
                    turn == null ||
                    !ticket.sameOperation(task) ||
                    !scheduler.executing(task) ||
                    !ticket.eligible(taskAccess)
                ) {
                    return@scheduled Result.failure(ApiException("原任务已变化。请先核对记录。"))
                }
                val savedPrompt = target.nativePending
                val targetProfile = target.botProfile
                if (savedPrompt != null &&
                    !savedPrompt.hasSubmissionRisk &&
                    savedPrompt.phonePrompt.isNotBlank() &&
                    targetProfile != null &&
                    !botPreferences
                        .prompts(targetProfile)
                        .matchesPromptSnapshot(
                            savedPrompt.phonePrompt,
                            savedPrompt.phonePromptFingerprint,
                            savedPrompt.phonePromptFirst,
                        )
                ) {
                    return@scheduled Result.failure(
                        ApiException("手机附加说明或自定义块设置已变更，已取消旧预约并保留原稿。", httpCode = 403, maybeAccepted = false),
                    )
                }
                val receipt = kotlinx.coroutines.CompletableDeferred<Result<Unit>>()
                turnCommands.connectNative(
                    target,
                    turn,
                    retrySubmission = false,
                    onAdmissionOutcome = { receipt.complete(it) },
                    expectedSessionEpoch = ticket.target.sessionEpoch,
                    retryTicket = ticket,
                    allowRetry = { scheduler.executing(task) },
                )
                receipt.await()
            },
            onExportSession = {
                if (state.current !== session ||
                    !transcriptAvailable ||
                    (currentRoom?.let { !groups.canReadRoom(it) } ?: !timelineReading.current())
                ) {
                    parity.commandPaletteController.reject("请先打开有记录的对话。")
                } else {
                    revealDestinationChat()
                    transcriptRequest = TranscriptRequest(TranscriptTool.Share)
                }
            },
            onReconnectServer = {
                coldStartRestore.retryHistory(state.current)
                directoryPolling.changed(parityBot)
            },
            onCheckUpdates = {
                val updater = AndroidUpdates.get(activity)
                if (updater != null) {
                    updatePanel.show()
                } else {
                    android.widget.Toast
                        .makeText(activity, "当前版本无需应用内更新检查", android.widget.Toast.LENGTH_SHORT)
                        .show()
                }
            },
            onOpenScheduledTasks = { prof ->
                val owner = (prof ?: primaryBot)?.let(taskAccess::owner)
                if (owner == null) {
                    state.hint = CHANGED_ROUTE_OWNER
                } else {
                    navigation.showDetail(HermesWorkspace.Schedule(sourceProfile = owner.profile, requestedOwner = owner))
                }
            },
            onOpenLibrary = { prof ->
                val owner = (prof ?: primaryBot)?.let(taskAccess::owner)
                if (owner == null) {
                    state.hint = CHANGED_ROUTE_OWNER
                } else {
                    navigation.showDetail(HermesWorkspace.Library(profile = owner.profile, requestedOwner = owner))
                }
            },
            canChangeTab = ::canChangeTab,
            onNavigate = ::navigateTab,
            onSelectBot = { target -> openBotDraft(target, state.authGeneration) },
            onContinueRoutineInChat = sessionNavigation::continueRoutineInChat,
            onSwitchServer = { leaveWorkspace(onSwitchServer) },
            onSignOut = { endSession(state.authGeneration, null) },
            onUnauthorized = ::handle401,
        )
        RootInboundDeepLinkHost(
            activity = activity,
            state = state,
            profiles = profiles,
            taskAccess = taskAccess,
            parity = parity,
            navigation = navigation,
            scheduleNavigation = scheduleNavigation,
            noticeOpenings = inboxState.noticeOpenings,
            recipient = resultCoordinator::privateDraftRecipient,
            canChat = ::canChat,
            canEditTarget = ::canEditTarget,
            isSessionDenied = ::isSessionDenied,
            openWorkspaceSession = { id, profile, draft, beforeOpen ->
                openWorkspaceSession(
                    id = id,
                    profile = profile,
                    draft = draft,
                    beforeOpen = beforeOpen,
                )
            },
            placePrivateDraft = ::placePrivateDraft,
            revealDestinationChat = ::revealDestinationChat,
            openBotDraft = ::openBotDraft,
        )
    }
}
