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
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.util.Consumer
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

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
    var requestedHistorySearch by remember(navigation) { mutableStateOf<HistorySearchRequest?>(null) }
    var historySearchOrigin by remember(navigation) { mutableStateOf<NavigationOrigin?>(null) }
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
    var accountInfo by remember(api, state.logged, state.authGeneration) { mutableStateOf<AuthAccountInfo?>(null) }
    var connectionStatus by remember(api) { mutableStateOf(ServerHealthState.CHECKING) }
    val capabilityReads = remember(api, state.logged, state.authGeneration) { CapabilityReads(scope) }
    val capabilitySnapshots = capabilityReads.values
    var scheduleCacheRevision by remember(workspaces) { mutableIntStateOf(0) }
    var branchCount by remember(state, state.authGeneration) { mutableIntStateOf(0) }
    val primaryBot = botDirectory?.defaultProfile

    fun stableReadingSessionId(s: SessionState): String? {
        if (s.hostedRoomKey != null || s.stale || s.placeholderSid || crossesForkBoundary(s)) return null
        return (s.storedSessionId ?: s.sessionId)?.takeIf { it.isNotBlank() }
    }

    fun nextRoute(): String? = nextProfile ?: profiles.directory?.defaultProfile

    fun canChat(profile: String?): Boolean = profiles.canStartChat(profile)

    fun roomSlot(s: SessionState): String? = s.hostedRoomKey ?: if (s === state.composer) s.composerSlot else null

    fun isSessionDenied(s: SessionState): Boolean =
        s.previewUnavailable ||
            profiles.awaitingDirectoryCheck ||
            personalAccess.awaitingRecovery(s) ||
            taskAccess.sessionHidden(s.botProfile, s.sessionId) ||
            taskAccess.sessionHidden(s.botProfile, s.storedSessionId) ||
            taskAccess.sessionHidden(s.botProfile, s.confirmedRealSid)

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
    var cachedLocation by remember(localSearch) { mutableStateOf<CachedSearchLocation?>(null) }
    var detachedSearchMatch by remember(localSearch) { mutableStateOf<DetachedSearchMatch?>(null) }
    val sessionSearchInvalidationEpochs = remember(localSearch, state.authGeneration) { mutableStateMapOf<String, Long>() }
    val searchRevision by localSearch.revision.collectAsState()

    fun currentSearchInvalidationEpoch(qualifiedKey: String): Long {
        if (searchRevision < 0L) return 0L
        return (sessionSearchInvalidationEpochs[qualifiedKey] ?: 0L) + localSearch.sessionInvalidationEpoch(qualifiedKey)
    }

    LaunchedEffect(localSearch, searchRevision) {
        cachedLocation?.let { loc ->
            if (loc.qualifiedSessionKey.isNotBlank() &&
                loc.invalidationEpoch != currentSearchInvalidationEpoch(loc.qualifiedSessionKey)
            ) {
                cachedLocation = null
            }
        }
        detachedSearchMatch?.let { detached ->
            if (detached.qualifiedSessionKey.isNotBlank() &&
                detached.invalidationEpoch != currentSearchInvalidationEpoch(detached.qualifiedSessionKey)
            ) {
                detachedSearchMatch = null
            }
        }
    }

    fun bumpSearchInvalidationEpochs(keys: Collection<String>) {
        for (k in keys) {
            if (k.isBlank()) continue
            sessionSearchInvalidationEpochs[k] = (sessionSearchInvalidationEpochs[k] ?: 0L) + 1L
        }
    }

    fun clearSearchMatchesForKeys(
        qualifiedKeys: Set<String>,
        localSessionKeys: Set<String> = emptySet(),
    ) {
        if (qualifiedKeys.isNotEmpty()) bumpSearchInvalidationEpochs(qualifiedKeys)
        cachedLocation?.let { loc ->
            val locQualified =
                loc.qualifiedSessionKey.ifBlank {
                    state.sessions[loc.sessionKey]?.let { profileSessionKey(it.botProfile, loc.storedId) }.orEmpty()
                }
            if ((locQualified.isNotEmpty() && locQualified in qualifiedKeys) || loc.sessionKey in localSessionKeys) {
                cachedLocation = null
            }
        }
        detachedSearchMatch?.let { detached ->
            if (detached.qualifiedSessionKey.isNotEmpty() && detached.qualifiedSessionKey in qualifiedKeys) {
                detachedSearchMatch = null
            }
        }
    }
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
        if (cachedLocation?.sessionKey != state.currentKey) cachedLocation = null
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

    var serverNotice by remember(api) { mutableStateOf<String?>(null) }
    val savedLogins =
        rememberServerLogins(
            activity.dashboard,
            api.origin.toString(),
            state.authGeneration,
            visible = workspace is HermesWorkspace.Settings || groupWorkgroup.showGroupManage,
        )
    var pendingSwitch by remember(api) { mutableStateOf<SavedServerSwitch?>(null) }

    fun switchDashboard(target: DashboardServer) {
        val dashboard = activity.dashboard
        if (!state.logged || dashboard.switching != null || dashboard.selected == target) return
        val generation = state.authGeneration
        val revision = dashboard.credentialRevision
        val request = SavedServerSwitch(target, dashboard::savedServerCredentialUserId)
        pendingSwitch = request
        scope.launch {
            val signedIn =
                request.signedInIfCurrent {
                    pendingSwitch === request &&
                        state.logged &&
                        generation == state.authGeneration &&
                        revision == dashboard.credentialRevision &&
                        dashboard.account?.api === api &&
                        target in dashboard.servers &&
                        dashboard.switching == null
                } ?: return@launch
            pendingSwitch = null
            serverNotice = null
            if (!signedIn) {
                workspace =
                    HermesWorkspace.Settings(
                        nextProfile ?: primaryBot,
                        initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
                        serverToLogin = target.originKey,
                    )
                return@launch
            }
            val failure = dashboard.switchTo(target)
            if (state.logged && generation == state.authGeneration && failure != null) {
                serverNotice = failure
                state.hint = failure
            }
        }
    }

    fun selectSavedServer(key: String) {
        pendingSwitch = null
        if (key == phoneOrigin.toString()) {
            activity.dashboard.showPhone()
            return
        }
        val target = activity.dashboard.servers.firstOrNull { it.originKey == key }
        if (target != null && target.origin != api.origin) switchDashboard(target)
    }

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

    val directoryOwner =
        rememberRootSessionDirectoryAndEvictionOwner(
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
            onClearSearchMatches = ::clearSearchMatchesForKeys,
        )
    val activeProfiles = directoryOwner.activeProfiles
    val directoryRouter = directoryOwner.directoryRouter
    val artifactReconciler = directoryOwner.artifactReconciler
    val observationCoordinator = directoryOwner.observationCoordinator
    val historyLoader = directoryOwner.historyLoader
    val directoryPolling = directoryOwner.directoryPolling
    val referenceAccess = directoryOwner.referenceAccess
    val transcripts = directoryOwner.transcripts
    val foregroundReplies = directoryOwner.foregroundReplies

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
    ): Boolean {
        val slot = roomSlot(s) ?: return false
        val sourceRoom = groups.roomForDraft(slot) ?: return false
        val position = groups.reading(sourceRoom)
        val previous = groups.pending(sourceRoom)
        val newSend = previous == null
        val attempt =
            GroupSendAttempt(
                previous?.takeIf {
                    it.consumeDraft == consumeDraft && it.sameDraft(text, files)
                },
            )
        if (s.groupSending || (text.isBlank() && files.isEmpty())) return false
        val auth = state.authGeneration
        s.groupSending = true
        scope.launch {
            var accepted = false
            try {
                val confirmed = groups.send(slot, text, files, attempt, consumeDraft = consumeDraft)
                if (auth != state.authGeneration || !state.logged) return@launch
                accepted = true
                if (consumeDraft) {
                    val remainingText = if (s.input.trim() == text.trim()) "" else s.input
                    check(s.saveComposer(s.queue, remainingText, s.draftAttachments - files.toSet())) { "原草稿未能更新，可重新确认发送" }
                }
                val wasCurrent = state.current === s
                groups.bind(confirmed.key, confirmed)
                val target = state.groupSession(confirmed.key, confirmed.profile, s)
                if (wasCurrent) state.currentKey = target.key
                groups.finishSend(confirmed.key)
                s.feedback.resolve(SessionIssue.Group)
                target.feedback.resolve(SessionIssue.Group)
                if (wasCurrent && newSend && inboxState.requestedGroupEvent == null && groups.reading(confirmed) == position) {
                    // Recomposition can replace the list when the reply banner and keyboard close.
                    // Clear the previous anchor before that new list takes its initial position.
                    groups.saveReading(confirmed, null, 0)
                    target.groupSentRevision++
                }
                if (slot != confirmed.key) groups.bind(slot, null)
                persistence.persist()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (auth == state.authGeneration) {
                    if (error is ApiException && error.httpCode == 401) {
                        handle401(auth)
                    } else {
                        s.feedback.report(SessionIssue.Group, attempt.notice(error, files))
                    }
                }
            } finally {
                s.groupSending = false
                finishEdit(accepted)
            }
        }
        return true
    }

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

    val turnFactory =
        RootTurnFactory(
            context =
                RootTurnContext(
                    activity = activity,
                    state = state,
                    api = api,
                    scope = scope,
                    prefs = prefs,
                    accountKey = accountKey,
                    dashboardAccount = dashboardAccount,
                    mobileActions = mobileActions,
                    navigation = navigation,
                    displaySettings = displaySettings,
                    directoryPollingRef = directoryPollingRef,
                ),
            auth =
                RootTurnAuthDeps(
                    profiles = profiles,
                    sprint = sprint,
                    taskAccess = taskAccess,
                    directoryRouter = directoryRouter,
                    botPreferences = botPreferences,
                    personalAccess = personalAccess,
                ),
            storage =
                RootTurnStorageDeps(
                    historyLoader = historyLoader,
                    persistence = persistence,
                    localSearch = localSearch,
                    artifactReconciler = artifactReconciler,
                    attachmentStore = attachmentStore,
                    workgroupStore = workgroupStore,
                    resultInbox = resultInbox,
                ),
            features =
                RootTurnFeatureDeps(
                    wave2 = wave2,
                    parity = parity,
                    referenceAccess = referenceAccess,
                    foregroundReplies = foregroundReplies,
                    groups = groups,
                    chatContracts = chatContracts,
                ),
            callbacks =
                RootTurnHostCallbacks(
                    canDisplayProfile = ::canDisplayProfile,
                    canChat = ::canChat,
                    isSessionDenied = ::isSessionDenied,
                    crossesForkBoundary = ::crossesForkBoundary,
                    canEditTarget = ::canEditTarget,
                    roomSlot = ::roomSlot,
                    sessionAliases = ::sessionAliases,
                    inputHistoryFor = ::inputHistoryFor,
                    branchPrefs = ::branchPrefs,
                    handle401 = ::handle401,
                    captureSubagents = ::captureSubagents,
                    watchSubagents = ::watchSubagents,
                    fetchTitle = ::fetchTitle,
                    sendGroup = ::sendGroup,
                    clearSearchMatchesForKeys = ::clearSearchMatchesForKeys,
                ),
        )
    val turnOrchestrator =
        remember(turnOwnerKey, activity, prefs, scope) {
            turnFactory.buildOrchestrator(primaryBot = primaryBot, minimal = minimal)
        }
    val turnCommands =
        RootTurnCommands(
            orchestrator = turnOrchestrator,
            state = state,
            historyLoader = historyLoader,
            localSearch = localSearch,
            displaySettings = displaySettings,
            clearSearchMatchesForKeys = ::clearSearchMatchesForKeys,
        )
    SideEffect {
        directoryPollingRef.set(directoryPolling)
        turnOrchestrator.publishPolicy(
            turnFactory.buildPolicy(
                primaryBot = primaryBot,
                dashboardAccount = dashboardAccount,
                minimal = minimal,
            ),
        )
    }
    DisposableEffect(turnOrchestrator) { onDispose { turnOrchestrator.retire() } }

    fun commitTurn(
        s: SessionState,
        turn: LiveTurn,
    ) = turnCommands.commitTurn(s, turn)

    fun holdDesktopDelivery(
        s: SessionState,
        turn: LiveTurn? = s.live,
    ) = turnCommands.holdDesktopDelivery(s, turn)

    fun inspectInterrupted(
        s: SessionState,
        turn: LiveTurn,
        manual: Boolean,
    ) = turnCommands.inspectInterrupted(s, turn, manual)

    fun connectNative(
        s: SessionState,
        turn: LiveTurn,
        retrySubmission: Boolean = false,
        onAdmissionOutcome: ((Result<Unit>) -> Unit)? = null,
        expectedSessionEpoch: Long? = null,
        prepared: PreparedProjectSession? = null,
        reviewDelivery: ReviewDelivery? = null,
        retryTicket: RecoveryTicket? = null,
        singleEntry: LocalQueueAction? = null,
        queueRoute: Long? = null,
        allowTakeover: (() -> Boolean)? = null,
        allowRetry: () -> Boolean = { true },
        mobileSendOwnership: MobileTemporarySendOwnership? = null,
        preflightLease: ExecutionLease? = null,
    ) = turnCommands.connectNative(
        s = s,
        turn = turn,
        retrySubmission = retrySubmission,
        onAdmissionOutcome = onAdmissionOutcome,
        expectedSessionEpoch = expectedSessionEpoch,
        prepared = prepared,
        reviewDelivery = reviewDelivery,
        retryTicket = retryTicket,
        singleEntry = singleEntry,
        queueRoute = queueRoute,
        allowTakeover = allowTakeover,
        allowRetry = allowRetry,
        mobileSendOwnership = mobileSendOwnership,
        preflightLease = preflightLease,
    )

    fun observeDirectorySession(s: SessionState) = turnCommands.observeDirectorySession(s)

    suspend fun startNative(
        s: SessionState,
        text: String,
        key: String,
        restoring: Boolean = false,
        fromQueue: Boolean = false,
        attachments: List<ComposerAttachment> =
            if (restoring) s.nativePending?.attachments.orEmpty() else s.draftAttachments,
        consumeDraft: Boolean = true,
        onAdmissionOutcome: ((Result<Unit>) -> Unit)? = null,
        displayText: String? = null,
        rewrittenReply: DraftReply? = null,
        singleEntry: LocalQueueAction? = null,
        reviewDelivery: ReviewDelivery? = null,
    ): Boolean =
        turnCommands.startNative(
            s = s,
            text = text,
            key = key,
            restoring = restoring,
            fromQueue = fromQueue,
            attachments = attachments,
            consumeDraft = consumeDraft,
            onAdmissionOutcome = onAdmissionOutcome,
            displayText = displayText,
            rewrittenReply = rewrittenReply,
            singleEntry = singleEntry,
            reviewDelivery = reviewDelivery,
        )

    fun applyLocalRewind(
        target: SessionState,
        targetMessageId: Long,
        newHeadId: Long?,
    ) = turnCommands.applyLocalRewind(target, targetMessageId, newHeadId)

    suspend fun submitRewoundTurn(
        target: SessionState,
        submissionId: String,
        draft: String,
        attachments: List<ComposerAttachment>,
        reply: DraftReply?,
    ) = turnCommands.submitRewoundTurn(target, submissionId, draft, attachments, reply)

    suspend fun sendDroppedPhoto(
        s: SessionState,
        file: ComposerAttachment,
    ): Boolean = turnCommands.sendDroppedPhoto(s, file)

    fun send(
        s: SessionState,
        text: String,
        fromEditor: Boolean = false,
        rememberInput: Boolean = false,
    ) = turnCommands.send(s, text, fromEditor, rememberInput)

    fun stop(
        s: SessionState,
        turn: LiveTurn,
    ) = turnCommands.stop(s, turn)

    fun retryLast(
        s: SessionState,
        confirmReplay: Boolean = false,
    ): Boolean = turnCommands.retryLast(s, confirmReplay)

    fun retryLast(
        s: SessionState,
        request: RetryLastRequest,
    ): Boolean = turnCommands.retryLast(s, request)

    fun toggleHistoryPart(
        s: SessionState,
        msgIndex: Int,
        partIndex: Int,
    ) = turnCommands.toggleHistoryPart(s, msgIndex, partIndex)

    fun toggleTimelinePart(
        s: SessionState,
        row: SubagentTimelineMessage,
        partIndex: Int,
    ) = turnCommands.toggleTimelinePart(s, row, partIndex)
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
        observeDirectorySession(s)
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
                        readsRef[0]?.entering(entry)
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
    ) = meetingController.showMeeting(origin, suggested)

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

    val searchReaders = routes.mapNotNull { taskAccess.owner(it) }
    val searchTargets = if (!networkOnline || networkRestricted) emptyList() else verifiedRoutes.filter(::canListSessions)
    val searchNetwork = if (instanceUsesRoute) network.epoch else 0L
    val sessionQuery =
        remember(taskAccess, sprint, searchReaders, searchTargets, searchNetwork, directoryRouter) {
            SessionQueryScope(taskAccess, sprint, searchReaders, searchTargets, ::handle401, directoryRouter::identityIndex)
        }
    val earlierSearchController = remember(accountKey, state.authGeneration) { EarlierMessageSearchController() }
    val earlierDirectoryEntries = state.directory.sessions() + sprint.archivedEntries.values.flatten()
    val earlierBotLabels =
        routes.associateWith { profile -> profiles.summaries[profile]?.label?.ifBlank { profile } ?: profile }
    val earlierOwnerSnapshot = routes.associateWith { "${profiles.avatarGrant(it)}:${historyLoader.sourceAt(it)}" }
    val earlierScopeKey =
        remember(
            accountKey,
            state.authGeneration,
            api.nativeGateway.authenticationGeneration,
            searchNetwork,
            profiles.directoryDenied,
            profiles.directoryVerified,
            verifiedRoutes,
            earlierOwnerSnapshot,
        ) {
            listOf(
                accountKey,
                state.authGeneration,
                api.nativeGateway.authenticationGeneration,
                searchNetwork,
                profiles.directoryDenied,
                profiles.directoryVerified,
                verifiedRoutes.sorted(),
                earlierOwnerSnapshot.toSortedMap().entries.joinToString("|") { "${it.key}=${it.value}" },
            )
        }
    val earlierFetcher =
        remember(historyLoader, localSearch, state, profiles, sprint) {
            val uiAuth = state.authGeneration
            object : EarlierHistoryPageFetcher {
                override suspend fun resolveInitialOffset(target: EarlierMessageTarget): Int {
                    val localSession =
                        state.sessions.values.firstOrNull {
                            !it.placeholderSid &&
                                it.botProfile == target.profile &&
                                it.historySessionId == target.storedSessionId.rawSessionId() &&
                                !it.previewUnavailable
                        }
                    if (localSession != null && localSession.serverLoaded > 0 && !localSession.noMore) {
                        return localSession.serverLoaded
                    }
                    val preview = localSearch.historyPreview(target.storedSessionId)
                    if (preview != null && preview.messages.isNotEmpty() && preview.hasMore) {
                        return preview.messages.size
                    }
                    return 0
                }

                override suspend fun loadPage(
                    target: EarlierMessageTarget,
                    offset: Int,
                    stillCurrent: () -> Boolean,
                ): SessionMessagesOutcome {
                    val grant =
                        profiles.avatarGrant(target.profile)
                            ?: return SessionMessagesOutcome.Failure("请先确认此 Bot 的访问权限。", false)
                    val owner = historyLoader.sourceAt(target.profile)
                    return historyLoader.fetchExactHistoryPage(
                        storedId = target.storedSessionId,
                        offset = offset,
                        expectedGrant = grant,
                        expectedOwner = owner,
                        manual = true,
                        stillCurrent = {
                            stillCurrent() &&
                                state.logged &&
                                state.authGeneration == uiAuth &&
                                canListSessions(target.profile) &&
                                !taskAccess.sessionHidden(target.profile, target.storedSessionId.rawSessionId())
                        },
                    )
                }
            }
        }
    val earlierMessageSearchHost =
        EarlierMessageSearchHost(
            controller = earlierSearchController,
            scopeKey = earlierScopeKey,
            directoryEntries = earlierDirectoryEntries,
            botLabels = earlierBotLabels,
            online = networkOnline,
            restricted = networkRestricted,
            directoryDenied = profiles.directoryDenied,
            directoryVerified = profiles.directoryVerified,
            canListSessions = ::canListSessions,
            isDenied = taskAccess::sessionHidden,
            fetcher = earlierFetcher,
        )

    fun openRemoteSearchResult(hit: RemoteSessionSearchHit) {
        if (!sessionQuery.canRead(hit) || !canListSessions(hit.profile)) return
        openWorkspaceSession(
            hit.sessionId,
            profile = hit.profile,
            sourceHint = hit.source,
            archived = hit.archived,
            beforeOpen = { target, entry ->
                sessionQuery.canRead(hit) &&
                    target.botProfile == hit.profile &&
                    (entry == null || entry.allKnownKeys().all { !taskAccess.sessionHidden(hit.profile, it) })
            },
        )
    }

    fun openSearchResult(hit: LocalSessionSearchHit) {
        val hitProfile = hit.entry.sessionId.sessionProfile()
        if (!canListSessions(hitProfile) || !sessionQuery.canRead(hit)) return
        cachedLocation = null
        val destination = directoryRouter.identityIndex().normalizedForRouting(hit.entry)
        selectDirectorySession(destination, skipObserve = destination.archived)
        val target = state.current
        if (target.botProfile != hitProfile || !sessionQuery.canRead(hit)) return
        val request = TimelineLocation(target.key, hit.messageId).boundTo(target)
        revealDestinationChat()
        val generation = state.authGeneration
        val qualifiedStoredKey = hit.entry.storedSessionId
        val startEpoch = currentSearchInvalidationEpoch(qualifiedStoredKey)
        scope.launch {
            val match = localSearch.cachedMessage(hit)
            if (!state.logged ||
                state.authGeneration != generation ||
                state.current !== target ||
                !canListSessions(hitProfile) ||
                !sessionQuery.canRead(hit) ||
                !request.belongsTo(target) ||
                target.previewUnavailable ||
                currentSearchInvalidationEpoch(qualifiedStoredKey) != startEpoch
            ) {
                return@launch
            }
            if (hit.messageId != null && target.historySessionId == hit.entry.storedSessionId.rawSessionId()) {
                cachedLocation =
                    match?.let {
                        CachedSearchLocation(
                            sessionKey = target.key,
                            storedId = hit.entry.storedSessionId.rawSessionId(),
                            message = it,
                            qualifiedSessionKey = qualifiedStoredKey,
                            invalidationEpoch = startEpoch,
                        )
                    }
                inboxState.requestLocation(hit.messageId?.let { target.locateHistoryRow(it) })
            } else if (match != null) {
                val resolved =
                    state.sessions.values.firstNotNullOfOrNull { candidate ->
                        if (candidate.botProfile == hitProfile &&
                            candidate.historySessionId == hit.entry.storedSessionId.rawSessionId() &&
                            hit.messageId != null
                        ) {
                            candidate.messages.firstOrNull { it.serverId == hit.messageId && it.role == DELEGATION_NOTICE_ROLE }
                        } else {
                            null
                        }
                    } ?: match
                detachedSearchMatch =
                    DetachedSearchMatch(
                        botProfile = hitProfile,
                        message = resolved,
                        qualifiedSessionKey = qualifiedStoredKey,
                        invalidationEpoch = startEpoch,
                    )
            }
        }
    }

    // ------------------------------------------------------------ 冷启动恢复

    val latestHoldDesktopDelivery by rememberUpdatedState { s: SessionState ->
        holdDesktopDelivery(s)
    }
    val latestStartNativeRestoring by rememberUpdatedState<suspend (SessionState, String, String) -> Boolean> { s, text, key ->
        startNative(s, text, key, restoring = true)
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
        LaunchedEffect(profiles, groupWorkgroup.inviteGroup) { restoreDefaultBot() }
        LaunchedEffect(profiles, profiles.loginExpired, profiles.directoryDenied) {
            if (profiles.loginExpired) {
                handle401(state.authGeneration)
            } else if (profiles.directoryDenied) {
                organization.retainProfiles(emptySet())
                readingPositions.retainProfiles(emptySet())
                capabilityReads.retain(emptySet())
                resultInbox.retainProfiles(emptySet())
                groups.retainProfiles(emptySet())
                sprint.clearRemoteState()
                workspaces.retain(setOf(null))
                state.directory = state.directory.copy(stored = state.directory.stored?.filter { it.sessionId.sessionProfile() == null })
                localSearch.retainProfiles(emptySet())
            }
        }
        LaunchedEffect(localSearch) {
            val preview = localSearch.directoryPreview()
            val current = state.directory
            val loaded = current.sessions().mapNotNull { it.sessionId.sessionProfile() }.toSet() + sprint.archivedEntries.keys
            val cached =
                preview.filter {
                    val profile = it.sessionId.sessionProfile()
                    canListSessions(profile) &&
                        (
                            !current.hasResult ||
                                profile in current.failedProfiles &&
                                profile !in loaded ||
                                current.loading &&
                                profile !in loaded
                        )
                }
            if (state.logged && cached.isNotEmpty()) {
                val (archived, active) = cached.partition { it.archived }
                for ((owner, rows) in archived.groupBy { it.sessionId.sessionProfile() }) {
                    if (owner != null) sprint.archivedEntries[owner] = rows
                }
                state.directory = current.copy(stored = (current.sessions() + active).sortedByDescending { it.lastActiveAt })
            }
        }
        LaunchedEffect(profiles, wave2, botDirectory, profiles.directoryVerified, profiles.directoryDenied) {
            clearRevokedProfileHistory(state.sessions.values, profiles.awaitingDirectoryCheck, state.turnExecution, ::canDisplayProfile)
            historyLoader.evictRevokedProfiles()
            if (detachedSearchMatch?.let { !canDisplayProfile(it.botProfile) } == true) detachedSearchMatch = null
            if (cachedLocation != null && !canDisplayProfile(state.current.botProfile)) cachedLocation = null
            if (state.logged) {
                state.sessions.values.toList().forEach { s ->
                    if (canChat(s.botProfile) &&
                        !s.previewUnavailable &&
                        !personalAccess.awaitingRecovery(s) &&
                        s.live == null &&
                        !state.turnExecution.hasActiveOwner(s) &&
                        !s.preparingPhonePrompt &&
                        (
                            s.nativePending != null ||
                                s.observedNative != null ||
                                coldStartRestore.hasDeferredDraft(s) ||
                                (s.lastCreateKey.isNotBlank() && !s.sessionId.isNullOrBlank() && !s.placeholderSid)
                        )
                    ) {
                        coldStartRestore.restorePending(s)
                    }
                }
                resumeAllowedSubagentWatches(state.sessions.values, ::canDisplayProfile, ::watchSubagents)
            }
            val found = botDirectory ?: return@LaunchedEffect
            if (!profiles.directoryVerified) return@LaunchedEffect
            val allowed = found.profiles.toSet()
            resultInbox.retainProfiles(allowed)
            if (nextProfile != null && nextProfile !in allowed) {
                botPreferences.select(null)
                nextProfile = null
            }
            groups.retainProfiles(allowed)
            sprint.retainProfiles(allowed)
            // An unverified directory has no active routes yet. Only the verified roster can remove bookmarks.
            wave2.retainAuthorizedProfiles(allowed)
            if (selectedBotFilter != null && selectedBotFilter !in allowed) selectedBotFilter = null
            organization.retainProfiles(allowed)
            readingPositions.retainProfiles(allowed, found.defaultProfile)
            capabilityReads.retain(allowed)
            workspaces.retain(verifiedRoutes.toSet() + null)
            localSearch.retainProfiles(allowed)
            if (!state.logged) return@LaunchedEffect
            restoreDefaultBot()
        }
        LaunchedEffect(
            state.logged,
            state.directory.checkedThrough,
            state.directory.stored,
            personalAccess.pending.takeIf { personalAccess.recovering },
        ) {
            if (!state.logged) return@LaunchedEffect
            val released = personalAccess.takeReleased(state.sessions)
            state.sessions.values.forEach { s ->
                val observed = s in released && s.observedNative != null && s.nativePending == null
                if ((!s.directoryViewOnly || observed) &&
                    canChat(s.botProfile) &&
                    !s.previewUnavailable &&
                    !personalAccess.awaitingRecovery(s) &&
                    s.live == null &&
                    s.runJob?.isActive != true &&
                    !s.preparingPhonePrompt &&
                    (
                        observed ||
                            s.nativePending != null ||
                            coldStartRestore.hasDeferredDraft(s) ||
                            (s.lastCreateKey.isNotBlank() && !s.sessionId.isNullOrBlank() && !s.placeholderSid)
                    )
                ) {
                    coldStartRestore.restorePending(s)
                }
            }
            resumeAllowedSubagentWatches(released, ::canDisplayProfile, ::watchSubagents)
        }

        val preferredBot by rememberUpdatedState(nextProfile)
        val recoveryReady = !personalAccess.recovering || (state.queueRestoreReady && profiles.directoryVerified)
        LaunchedEffect(
            activity,
            historyLoader,
            profiles.directoryVerified,
            botDirectory?.profiles,
            profiles.grantRevision,
            networkRevision,
            personalAccess,
            recoveryReady,
        ) {
            if (!recoveryReady) return@LaunchedEffect
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for (sid in personalAccess.pending) {
                    if (!personalAccess.recovering) {
                        if (canDisplayProfile(sid.sessionProfile())) historyLoader.loadHistoryPage(sid, 0)
                        continue
                    }
                    val profile = sid.sessionProfile() ?: continue
                    // Listing a directory and reading one known physical conversation are separate grants.
                    if (!canDisplayProfile(profile) || sprint.isPhysicalSessionDenied(profile, sid)) continue
                    val grant = profiles.avatarGrant(profile) ?: continue
                    val owner = historyLoader.sourceAt(profile)
                    val auth = state.authGeneration

                    fun current() =
                        state.logged &&
                            state.authGeneration == auth &&
                            state.queueRestoreReady &&
                            profiles.directoryVerified &&
                            profiles.avatarGrant(profile) == grant &&
                            historyLoader.sourceAt(profile) == owner &&
                            canDisplayProfile(profile) &&
                            !sprint.isPhysicalSessionDenied(profile, sid)
                    val result = historyLoader.fetchExactHistoryPage(sid, 0, grant, owner, manual = false, stillCurrent = ::current)
                    if (result is SessionMessagesOutcome.Success && current()) {
                        personalAccess.verifiedPhysical(sid, state.sessions.values)
                        directoryOwner.onSessionAvailable(sid)
                    }
                }
            }
        }
        // Only the selected instance needs a version read before the user opens the server list.
        val selectedOrigin = activity.dashboard.servers.firstOrNull { it.origin == api.origin }
        val connected = !instanceUsesRoute || (network.kind != RouteKind.UNKNOWN && !network.disconnected)
        val lastObservedNetwork = remember(wave2, state.authGeneration) { mutableStateOf(networkRevision) }
        LaunchedEffect(activity, wave2, state.authGeneration, networkRevision, selectedOrigin, connected) {
            if (!connected) return@LaunchedEffect
            val selected = selectedOrigin ?: return@LaunchedEffect
            val auth = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val changed = lastObservedNetwork.value != networkRevision
                lastObservedNetwork.value = networkRevision
                wave2.refreshServerHealth(listOf(selected), auth, force = changed)
            }
        }
        val instanceRevision = if (instanceUsesRoute) networkRevision else 0
        val readServices = api.services
        val scheduleProfile =
            (state.current.botProfile ?: profiles.directory?.defaultProfile)
                ?.takeIf { profiles.directoryVerified && it in profiles.directory?.profiles.orEmpty() }
        LaunchedEffect(activity, workspaces, readServices, scheduleProfile, instanceRevision, connected) {
            val profile = scheduleProfile ?: return@LaunchedEffect
            if (!connected) return@LaunchedEffect
            val auth = state.authGeneration
            val jobs = readServices.rest("/api/cron/jobs", profile = profile)
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                pollWorkspaceReads(750, 60_000, { handle401(auth) }, readServices, { listOf(jobs) }) {
                    prewarmScheduledTasks(api.scheduledTasks(profile, automaticReads = true), workspaces.forProfile(profile))
                    scheduleCacheRevision++
                }
            }
        }
        LaunchedEffect(activity, profiles, readServices, instanceRevision, connected) {
            if (!connected) return@LaunchedEffect
            val auth = state.authGeneration
            val directory = listOf(readServices.rest("/api/profiles"), readServices.rest("/api/profiles/active"))
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    pollWorkspaceReads(0, 60_000, { handle401(auth) }, readServices, { directory }) {
                        profiles.refreshInForeground(preferredBot)
                    }
                }
                launch {
                    try {
                        val target = readServices.rest("/api/auth/me")
                        if (!readServices.local) readServices.awaitRead(target)
                        val epoch = readServices.epochFor(target)
                        val info = api.capabilities.accountInfo()
                        if (state.logged &&
                            state.authGeneration == auth &&
                            readServices === api.services &&
                            readServices.epochFor(target) == epoch
                        ) {
                            accountInfo = info
                            if (info != null) connectionStatus = ServerHealthState.HEALTHY
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: ApiException) {
                        if (error.httpCode == 401) {
                            handle401(auth)
                        } else if (state.logged && state.authGeneration == auth) {
                            connectionStatus = ServerHealthState.UNKNOWN
                        }
                    } catch (_: Exception) {
                        if (state.logged && state.authGeneration == auth) {
                            connectionStatus = ServerHealthState.UNREACHABLE
                        }
                    }
                }
            }
        }
        LaunchedEffect(activity, groups, verifiedRoutes, profiles.directoryVerified, readServices, instanceRevision, connected) {
            if (!connected || !profiles.directoryVerified || verifiedRoutes.isEmpty()) return@LaunchedEffect
            val auth = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for (host in verifiedRoutes) {
                    val gateway = readServices.gatewayReads(host)
                    launch {
                        val seats = gateway + readServices.rpc("groups.capabilities", host)
                        pollWorkspaceReads(150, 60_000, { handle401(auth) }, readServices, { seats }) { groups.seats(host) }
                    }
                    launch {
                        val rooms = gateway + readServices.rpc("groups.list", host)
                        pollWorkspaceReads(400, 45_000, { handle401(auth) }, readServices, { rooms }) {
                            groups.refreshRooms(host, manual = false)
                        }
                    }
                }
            }
        }
        LaunchedEffect(activity, workspaces, verifiedRoutes, readServices, instanceRevision, connected) {
            if (!connected) return@LaunchedEffect
            val auth = state.authGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for ((index, profile) in verifiedRoutes.withIndex()) {
                    launch {
                        // A comparison uses REST history only. No ticket, socket, attach or session activation.
                        pollWorkspaceReads(1_500 + index * 250L, 90_000, { handle401(auth) }, readServices, { emptyList() }) {
                            prewarmParallelComparisons(
                                ParallelStore(branchPrefs(profile)),
                                api.parallelBackend(api.nativeGateway.forSession(profile)),
                                workspaces.forProfile(profile),
                            )
                        }
                    }
                }
            }
        }
        val queueRoute = remember(state, api, state.authGeneration) { QueueRouteGuard(taskAccess.routeEpoch) }
        DisposableEffect(activity, transcripts, directoryPolling, verifiedRoutes, networkRevision, network.epoch) {
            val auth = state.authGeneration
            val dispatchRoute = taskAccess.routeEpoch
            queueRoute.changed(dispatchRoute, state.sessions.values + state.composer)
            val lifecycle = activity.lifecycle
            var visible by mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            val observer =
                LifecycleEventObserver { owner, _ ->
                    visible = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                }
            lifecycle.addObserver(observer)
            // One dispatcher for the composer and bubble. Directory polling still stops with the activity.
            val worker =
                state.appScope.launch {
                    fun dispatchFor(s: SessionState): QueueDispatch? {
                        if (s.queue.entries.isEmpty() ||
                            !canChat(s.botProfile) ||
                            isSessionDenied(s) ||
                            taskAccess.routeEpoch != dispatchRoute ||
                            sprint.serverQueueHeld[s.key] == true ||
                            sprint.serverQueueResuming[s.key] == true
                        ) {
                            return null
                        }
                        // Keep FIFO through the last explicit bubble reply, even if its window has since closed.
                        if (!visible && s.queue.entries.none { it.fromBubble }) return null
                        val states = state.directory.activities
                        val verified = activeProfiles[s.botProfile]
                        if (verified == null && !s.queueIdleConfirmed && s.attachmentState != AttachmentState.Detached) return null
                        val known = verified == true
                        val index = directoryRouter.identityIndex()
                        if (index.crossesForkBoundary(s)) return null
                        val status = index.sessionActivity(s, states)
                        if (status != null) return s.queueDispatch(known, status)
                        val row = index.findDirectoryEntry(s)
                        return s.queueDispatch(known, row?.activityIn(states, index.forkChildKeys))
                    }
                    snapshotFlow {
                        if (!state.queueRestoreReady) return@snapshotFlow emptyList()
                        state.sessions.values.mapNotNull(::dispatchFor)
                    }.collect { candidates ->
                        for (candidate in candidates) {
                            val (s, head, verifyIdle) = candidate
                            if (!state.logged || state.authGeneration != auth || state.sessions[s.key] !== s) continue
                            if (dispatchFor(s) != candidate) continue
                            s.live?.takeIf { it.finished }?.let { commitTurn(s, it) }
                            if (verifyIdle) {
                                // session.resume opens a conversation and may clear notifications.
                                // Wait for the already running activity stream. If the server
                                // cannot verify the target, leave the original queue for review.
                                if (s.attachmentState == AttachmentState.Detached || activeProfiles[s.botProfile] == false) {
                                    s.pausePendingQueue("请打开原会话，核对队列后继续发送。")
                                }
                            } else {
                                startNative(s, head.text, head.id, fromQueue = true, attachments = head.attachments)
                            }
                        }
                    }
                }
            onDispose {
                worker.cancel()
                lifecycle.removeObserver(observer)
            }
        }
        LaunchedEffect(activity, transcripts, directoryPolling, verifiedRoutes, networkRevision) {
            val auth = state.authGeneration
            val gatewayAuth = api.nativeGateway.authenticationGeneration
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    for (profile in verifiedRoutes) {
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .directoryChanges
                                .collect { change ->
                                    if (change.profile == profile && state.logged && state.authGeneration == auth) {
                                        directoryPolling.hinted(change)
                                    }
                                }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .groupChanges
                                .collectRoomRefreshes(profile, notify = { groups.handleGroupChangeHint(it) }) { rooms ->
                                    if (!state.logged ||
                                        state.authGeneration != auth ||
                                        readServices !== api.services ||
                                        gatewayAuth != api.nativeGateway.authenticationGeneration
                                    ) {
                                        return@collectRoomRefreshes
                                    }
                                    try {
                                        groups.refreshRooms(profile, rooms, manual = false)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        // Best-effort room refresh.
                                    }
                                }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .btwEvents
                                .collect { signal -> sprint.onBtwNotification(signal) }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .backgroundEvents
                                .collect { signal -> wave2.onBackgroundEvent(signal) }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .moaEvents
                                .collect { signal -> wave2.onMoaEvent(signal) }
                        }
                        launch {
                            api.nativeGateway
                                .forSession(profile)
                                .reactionEvents
                                .collect { signal -> wave2.onReactionEvent(signal) }
                        }
                    }
                    for (profile in verifiedRoutes) {
                        suspend fun watchActivity(activityGrant: Long) {
                            try {
                                api.nativeGateway.forSession(profile).watchSessionActivity(
                                    gatewayAuth,
                                    isRelevant = { id ->
                                        val qualified = profileSessionKey(profile, id)
                                        val forkChildKeys = currentForkChildKeys()
                                        val forkParents = currentForkParentMap()
                                        state.directory.sessions().any {
                                            val row = it.normalizedForForks(forkChildKeys, forkParents)
                                            qualified in row.aliases ||
                                                qualified == row.storedSessionId ||
                                                qualified == row.sessionId
                                        } ||
                                            state.sessions.values.any {
                                                it.botProfile == profile &&
                                                    it.sessionId == id &&
                                                    it.live?.native != null
                                            }
                                    },
                                ) { snapshot ->
                                    if (state.authGeneration == auth &&
                                        state.logged &&
                                        gatewayAuth == api.nativeGateway.authenticationGeneration &&
                                        profiles.directoryVerified &&
                                        profiles.avatarGrant(profile) == activityGrant
                                    ) {
                                        val reconnected = activeProfiles[profile] != true && snapshot != null
                                        val observed = observedActivity(profile)
                                        if (reconnected && activeProfiles[profile] == false) {
                                            observed?.invalidateDirectory()
                                            directoryPolling.changed(profile)
                                        }
                                        activeProfiles[profile] = snapshot != null
                                        if (profile == primaryBot) directoryPolling.setChangeEventsAvailable(snapshot?.changeEvents == true)
                                        if (snapshot == null) {
                                            observed?.receiveSnapshot(state.sessions.values, null, ::canObserve)
                                        } else {
                                            val before = state.directory.activities.filterKeys { it.sessionProfile() == profile }
                                            val updated = snapshot.states.mapKeys { profileSessionKey(profile, it.key) }
                                            if (before != updated) {
                                                val started =
                                                    updated.any { (id, status) ->
                                                        status != NativeSessionActivity.Idle &&
                                                            (before[id] == null || before[id] == NativeSessionActivity.Idle)
                                                    }
                                                if (started) observed?.invalidateDirectory()
                                                directoryPolling.changed(profile)
                                            }
                                            val otherProfiles = state.directory.activities.filterKeys { it.sessionProfile() != profile }
                                            state.directory =
                                                state.directory.copy(
                                                    activities =
                                                        otherProfiles + updated,
                                                )
                                            if (observed != null) {
                                                observed.receiveSnapshot(state.sessions.values, updated, ::canObserve)
                                                reconcileObservedActivity(observed)
                                            }
                                            for (s in state.sessions.values) {
                                                if (s.botProfile != profile) continue
                                                val id = s.sessionId ?: continue
                                                val turn = s.live ?: continue
                                                val status = snapshot.states[id]
                                                if ((reconnected || before[profileSessionKey(profile, id)] != status) &&
                                                    turn.native?.recoveryAction == NativeRecoveryAction.Reconnect &&
                                                    s.runJob?.isActive != true &&
                                                    s.nativePending?.hasSubmissionRisk == true
                                                ) {
                                                    inspectInterrupted(s, turn, manual = false)
                                                }
                                                if (status == null || status == NativeSessionActivity.Idle) {
                                                    turn.native?.checkAfterSilence(turn)
                                                }
                                            }
                                        }
                                    }
                                }
                            } catch (error: ApiException) {
                                if (error.httpCode == 401) handle401(auth)
                            }
                        }

                        launch {
                            snapshotFlow {
                                // The revision tracks mutations of the grant map. Only this profile's value restarts its reader.
                                profiles.grantRevision
                                profiles.avatarGrant(profile)
                            }.collectLatest { grant ->
                                if (activeProfiles.remove(profile) != null) {
                                    observationCoordinator.resetActivity(profile)
                                    directoryPolling.changed(profile)
                                }
                                if (grant != null) watchActivity(grant)
                            }
                        }
                    }
                    launch {
                        var lastDirectoryCheck = 0L
                        snapshotFlow { Triple(state.directory.checkedThrough, directoryOwner.visibleSessions, state.directory.activities) }
                            .collect { (checkedThrough, visible, _) ->
                                val rows = state.directory.sessions()
                                val selected = state.current
                                val previewIndex = directoryRouter.identityIndex()
                                val forkChildKeys = previewIndex.forkChildKeys
                                rows.firstOrNull { previewIndex.findLocalSession(it, listOf(selected)) === selected }?.let { entry ->
                                    if (!isSessionDenied(selected) && (selected.live?.finished != false || selected.messages.isEmpty())) {
                                        directorySession(entry)
                                        historyLoader.requestSessionHistory(selected)
                                    }
                                }
                                val candidates =
                                    state.directory.previewCandidates(visible, forkChildKeys) { row ->
                                        val owner = row.sessionId.sessionProfile()
                                        owner != null &&
                                            canListSessions(owner) &&
                                            profiles.avatarGrant(owner) != null &&
                                            row.allKnownKeys().all { key ->
                                                key.sessionProfile() == owner && !taskAccess.sessionHidden(owner, key.rawSessionId())
                                            }
                                    }
                                transcripts.prefetch(
                                    candidates.mapNotNull { entry ->
                                        val s = previewIndex.findLocalSession(entry, state.sessions.values)
                                        val version = entry.transcriptFingerprint()
                                        version.takeUnless {
                                            s?.appliedHistory == it || (s?.live?.finished == false && s.messages.isNotEmpty())
                                        }
                                    },
                                    retryFailed = checkedThrough > lastDirectoryCheck,
                                )
                                lastDirectoryCheck = checkedThrough
                            }
                    }
                    // Waiting for the verified Bot list is not a failed directory request.
                    if (verifiedRoutes.isNotEmpty()) directoryPolling.whileVisible()
                } finally {
                    activeProfiles.clear()
                    observationCoordinator.resetActivity()
                    state.sessions.values.forEach {
                        it.queueIdleConfirmed = false
                        if (it.live == null && it.runJob?.isActive != true && it.attachmentState == AttachmentState.Attached) {
                            it.attachmentState = AttachmentState.Detached
                        }
                    }
                    directoryPolling.setChangeEventsAvailable(false)
                    transcripts.pausePrefetch()
                }
            }
        }
    }

    LaunchedEffect(state.logged) {
        if (!state.logged) return@LaunchedEffect
        // 冷启动失败（网络/5xx）时 restored 不置位：最多再补两次，成功后立即停。
        // 每次都要等这次 restore 真正结束再重试（P0-1），不能 4s 后盲发下一次。
        runRestoreAttempts(
            maxTries = 3,
            retryDelayMs = 4_000L,
            isRestored = { state.restored },
            isRestoring = { state.restoring },
            attempt = { coldStartRestore.restoreOnce() },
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

    fun shareAccountLabel(): String = formatShareAccount(api.origin, api.userId, accountInfo, shareLocale)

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
    var choiceRecheck by remember(session, state.authGeneration) { mutableIntStateOf(0) }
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
            choiceRecheck++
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
        if (sprint.deferredHints[session.key] == pendingChoice) choiceRecheck++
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
        choiceRecheck,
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
    LaunchedEffect(state.logged, state.authGeneration, libraryRoute, profiles.directoryVerified, profiles.directoryDenied) {
        if (!state.logged || !canDisplayProfile(libraryRoute)) {
            branchCount = 0
            return@LaunchedEffect
        }
        val store = ParallelStore(branchPrefs(libraryRoute))
        ParallelStore.changes.collect {
            branchCount =
                withContext(Dispatchers.IO) {
                    runCatching { store.list().size }.getOrDefault(0)
                }
        }
    }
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
    val resultAccessEnv =
        ResultInboxAccessEnv(
            api = api,
            state = state,
            resultInbox = resultInbox,
            workspaces = workspaces,
            groups = groups,
            profiles = profiles,
            sprint = sprint,
            markers = markers,
        )
    val resultReviewEnv =
        ResultInboxReviewEnv(
            taskAccess = taskAccess,
            wave2 = wave2,
            accountLibrary = accountLibrary,
            directoryRouter = directoryRouter,
            timelineReading = timelineReading,
            historyLoader = historyLoader,
            parity = parity,
            navigation = navigation,
        )
    val resultAccess =
        rememberRootResultAndInboxAccess(
            env = resultAccessEnv,
            reviewEnv = resultReviewEnv,
            inputs =
                ResultInboxAccessInputs(
                    session = session,
                    currentRoom = currentRoom,
                    currentRoomSlot = currentRoomSlot,
                    transcriptAvailable = transcriptAvailable,
                    scheduleProfile = scheduleProfile,
                    workspace = workspace,
                    routes = routes,
                    botDirectory = botDirectory,
                    onScheduleCacheChanged = { scheduleCacheRevision++ },
                ),
            callbacks =
                ResultInboxAccessCallbacks(
                    roomSlot = ::roomSlot,
                    inputHistoryGrant = ::inputHistoryGrant,
                    canDisplayProfile = ::canDisplayProfile,
                    isSessionDenied = ::isSessionDenied,
                ),
        )
    readsRef[0] = resultAccess.reads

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

    @Composable
    fun RecheckConversations(current: SessionState? = null) {
        val generation = state.authGeneration

        fun canReview(bot: String) =
            (!personalAccess.recovering || state.queueRestoreReady) &&
                profiles.directoryVerified &&
                !profiles.directoryDenied &&
                canListSessions(bot)
        val held =
            if (current == null) {
                heldConversations(state, ::canReview, sprint::isPhysicalSessionDenied)
            } else {
                listOfNotNull(current.botProfile?.takeIf(::canReview)?.let { HeldConversation(current, it) })
            }
        key(accountKey, generation, current) {
            ConversationRecheckAction(
                requests = held,
                check = { requests ->
                    if (!state.logged || generation != state.authGeneration) return@ConversationRecheckAction emptyList()
                    val found =
                        recheckConversations(
                            requests,
                            state,
                            api,
                            profiles,
                            sprint,
                            historyLoader,
                            unavailable = ::evictUnavailablePhysicalSession,
                            deniedDirectory = { bot ->
                                sprint.setDirectoryDenied(bot, true)
                                resultInbox.invalidateDeniedNotifications()
                                sprint.archivedEntries.remove(bot)
                                archives.forget(bot)
                            },
                            unauthorized = ::handle401,
                        )
                    if (found.isNotEmpty() && state.logged && generation == state.authGeneration) {
                        persistence.persist(sync = true)
                        directoryPolling.pull()
                    }
                    found
                },
                visible = { item ->
                    state.logged &&
                        generation == state.authGeneration &&
                        item.current(state) &&
                        canReview(item.profile) &&
                        !isSessionDenied(item.target)
                },
                open = { target -> openLocalEntry(ConversationReads.Entry(target, localSnapshot(target))) },
                currentOnly = current != null,
            )
        }
    }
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
    LaunchedEffect(activity.pendingQuickReplyReturn, profiles.directoryVerified, state.logged) {
        val record = activity.pendingQuickReplyReturn ?: return@LaunchedEffect
        if (!state.logged || !profiles.directoryVerified) return@LaunchedEffect
        if (!activity.consumeQuickReplyReturn(record)) return@LaunchedEffect
        val activeAccount = dashboardAccount
        val matchesAccount =
            activeAccount != null &&
                externalHandoffAccountHash(activeAccount.storage.identity) == record.accountKeyHash &&
                activeAccount.api.origin
                    .toString()
                    .trimEnd('/') == record.origin.trimEnd('/')
        if (!matchesAccount ||
            !canListSessions(record.profile) ||
            taskAccess.sessionHidden(record.profile, record.sessionId)
        ) {
            Toast.makeText(ctx, "请连接原账号后打开原会话核对草稿。", Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        val opened =
            openWorkspaceSession(record.sessionId, profile = record.profile) { target, directory ->
                target.botProfile == record.profile &&
                    target.hostedRoomKey == null &&
                    !target.previewUnavailable &&
                    !isSessionDenied(target) &&
                    directory?.archived != true &&
                    directory?.allKnownKeys()?.any { taskAccess.sessionHidden(record.profile, it) } != true
            }
        if (opened) {
            val current = state.current
            if (current.botProfile == record.profile &&
                current.sessionId == record.sessionId &&
                current.hostedRoomKey == null &&
                !current.placeholderSid &&
                !current.previewUnavailable &&
                !isSessionDenied(current) &&
                !taskAccess.sessionHidden(record.profile, record.sessionId)
            ) {
                current.absorbPendingExternalDrafts(
                    state.drafts,
                    localSessionSlot(record.profile, record.sessionId, localArchive = false),
                )
            }
        }
    }
    val currentProgressJumpLocale by rememberUpdatedState(LocalHermesLocale.current)
    LaunchedEffect(
        activity.pendingAgentProgressJump,
        profiles.directoryVerified,
        profiles.directoryDenied,
        state.logged,
        state.restored,
        parity.agentProgressPublisher,
    ) {
        val route = activity.pendingAgentProgressJump ?: return@LaunchedEffect
        if (!state.logged) {
            if (activity.consumeAgentProgressJump(route)) {
                Toast.makeText(ctx, AgentProgressCopy.staleJumpNoAccount(currentProgressJumpLocale), Toast.LENGTH_LONG).show()
            }
            return@LaunchedEffect
        }
        if (profiles.directoryDenied) {
            if (activity.consumeAgentProgressJump(route)) {
                Toast.makeText(ctx, AgentProgressCopy.staleJumpDenied(currentProgressJumpLocale), Toast.LENGTH_LONG).show()
            }
            return@LaunchedEffect
        }
        if (!state.restored || !profiles.directoryVerified) return@LaunchedEffect
        if (!activity.consumeAgentProgressJump(route)) return@LaunchedEffect
        val authorizedSet =
            filterAuthorizedProgressProfiles(
                profiles = verifiedRoutes,
                isDirectoryDenied = { prof -> !canListSessions(prof) },
            )
        val localCandidates =
            buildList {
                addAll(state.sessions.values)
                if (state.sessions[state.composer.key] !== state.composer) add(state.composer)
            }
        val localMatches =
            localCandidates.filter { target ->
                target.botProfile == route.profileKey &&
                    target.hostedRoomKey == null &&
                    !target.stale &&
                    !target.archivedKnown &&
                    !isSessionDenied(target) &&
                    (
                        target.sessionId == route.sessionKey ||
                            target.storedSessionId == route.sessionKey ||
                            target.key == route.sessionKey
                    )
            }
        val localTarget = localMatches.singleOrNull()
        val dirKey = profileSessionKey(route.profileKey, route.sessionKey)
        val dirMatches =
            state.directory.sessions().filter { row ->
                row.sessionId == dirKey || row.storedSessionId == dirKey
            }
        val dirTarget = dirMatches.singleOrNull()
        val validation =
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = accountKey,
                activeServerOrigin = api.origin.toString(),
                authorizedProfiles = authorizedSet,
                isExpiredOrDismissed = parity.agentProgressPublisher.isRouteDismissedOrSuperseded(route),
                isSessionValid = { profileKey, sessionKey, runKey ->
                    when {
                        localMatches.size > 1 || dirMatches.size > 1 -> false
                        localTarget != null -> {
                            val live = localTarget.live
                            val runValid =
                                isAgentProgressLocalRunValid(
                                    routeRunKey = runKey,
                                    routeSessionKey = sessionKey,
                                    liveRunKey = live?.startedAt?.toString(),
                                    liveFinished = live?.finished == true,
                                )
                            val dirBlocked =
                                dirTarget != null &&
                                    (
                                        dirTarget.archived ||
                                            !dirTarget.allowsWorkspaceTarget(profileKey) {
                                                taskAccess.sessionHidden(profileKey, it)
                                            }
                                    )
                            runValid && !dirBlocked
                        }
                        dirTarget != null ->
                            !dirTarget.archived &&
                                dirTarget.allowsWorkspaceTarget(profileKey) {
                                    taskAccess.sessionHidden(profileKey, it)
                                } &&
                                !taskAccess.sessionHidden(profileKey, sessionKey)
                        else -> false
                    }
                },
            )
        if (validation !is AgentProgressJumpValidation.Valid) {
            Toast.makeText(ctx, AgentProgressCopy.staleJumpDenied(currentProgressJumpLocale), Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
            Toast.makeText(ctx, AgentProgressCopy.staleJumpFinishEdit(currentProgressJumpLocale), Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        val opened =
            when {
                localTarget != null ->
                    openLocalEntry(
                        ConversationReads.Entry(localTarget, localSnapshot(localTarget)),
                    )
                dirTarget != null -> {
                    val sid = dirTarget.sessionId.rawSessionId().ifBlank { route.sessionKey }
                    openWorkspaceSession(
                        id = sid,
                        profile = route.profileKey,
                    ) { target, directory ->
                        target.botProfile == route.profileKey &&
                            target.hostedRoomKey == null &&
                            !target.previewUnavailable &&
                            !isSessionDenied(target) &&
                            directory?.archived != true &&
                            directory?.allKnownKeys()?.any {
                                taskAccess.sessionHidden(route.profileKey, it)
                            } != true
                    }
                }
                else -> false
            }
        if (!opened) {
            Toast.makeText(ctx, AgentProgressCopy.staleJumpOpenFailed(currentProgressJumpLocale), Toast.LENGTH_LONG).show()
        }
    }

    val resultUiContext =
        ResultInboxUiContext(
            activity = activity,
            scope = scope,
            dashboardAccount = dashboardAccount,
            accountKey = accountKey,
            minimal = minimal,
            scheduleNavigation = scheduleNavigation,
            organization = organization,
            personalAccess = personalAccess,
            approvalJobSelections = approvalJobSelections,
            verifiedRoutes = verifiedRoutes,
        )
    val resultUiSnapshot =
        ResultInboxUiSnapshot(
            session = session,
            currentRoom = currentRoom,
            inboxItems = inboxItems,
            branchCount = branchCount,
            scheduleCacheRevision = scheduleCacheRevision,
            chatContracts = chatContracts,
            networkOnline = networkOnline,
            networkRestricted = networkRestricted,
        )
    val resultActions =
        ResultInboxActions(
            canChat = ::canChat,
            canListSessions = ::canListSessions,
            canEditTarget = ::canEditTarget,
            currentForkParentMap = { currentForkParentMap() },
            localSnapshot = ::localSnapshot,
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
            openLocalEntry = ::openLocalEntry,
            selectGroup = ::selectGroup,
            draftForGroup = ::draftForGroup,
            revealDestinationChat = ::revealDestinationChat,
            handle401 = ::handle401,
            evictUnavailablePhysicalSession = ::evictUnavailablePhysicalSession,
        )
    val resultCoordinator =
        rememberRootResultAndInboxCoordinator(
            inboxState = inboxState,
            accessEnv = resultAccessEnv,
            reviewEnv = resultReviewEnv,
            access = resultAccess,
            uiContext = resultUiContext,
            uiSnapshot = resultUiSnapshot,
            actions = resultActions,
        )
    RootResultAndInboxOverlaysHost(
        inboxState = inboxState,
        accessEnv = resultAccessEnv,
        reviewEnv = resultReviewEnv,
        access = resultAccess,
        uiContext = resultUiContext,
        uiSnapshot = resultUiSnapshot,
        actions = resultActions,
        coordinator = resultCoordinator,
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
                    startNative(target, text, key, attachments = emptyList(), consumeDraft = false)
                },
            )
        }

    fun createFork(
        message: ChatMsg,
        initialDraft: String?,
        permitted: () -> Boolean,
    ) {
        val auth = state.authGeneration
        val edit = session.rewrite?.takeIf { it.message == message && initialDraft != null }
        if (!permitted()) {
            session.queueNotice = "原会话或连接已变化。请重新选择。"
            return
        }
        forkAction.start(
            state.appScope,
            ForkSource(session, message),
            canNavigate = {
                permitted() &&
                    state.logged &&
                    state.authGeneration == auth &&
                    state.current === session &&
                    workspace == null &&
                    navigation.page == HomePage.Chat
            },
            onOpen = openFork@{ destination ->
                val id = destination.child
                val owner = session.botProfile
                if (owner == null || taskAccess.sessionHidden(owner, id) || !permitted()) {
                    state.hint = "已停止切换。请在原会话中核对分支。"
                    return@openFork false
                }
                val child =
                    state.sessions.values.firstOrNull {
                        it.botProfile == session.botProfile &&
                            (it.sessionId == id || it.storedSessionId == id)
                    }
                        ?: state.trackSession(id, session.botProfile, exactSlotOnly = true).also {
                            // Only a verified branch receipt inherits its direct parent's channel before directory refresh.
                            it.sourceChannel = session.sourceChannel?.takeIf(::isVerifiedDirectSource)
                        }
                if (child.title.isNullOrBlank()) child.title = destination.title
                if (destination.watermark == null) child.pendingForkSnapshot = id
                if (child.messages.isEmpty() && child.appliedHistory == null) {
                    child.forkPreview = forkPreview(session.displayHistory, destination.sourceRowIds)
                }
                val cleanDraft = initialDraft?.takeIf(String::isNotBlank)
                val opened =
                    openWorkspaceSession(id, destination.watermark, owner, draft = cleanDraft) { target, _ ->
                        permitted() &&
                            target === child &&
                            target.botProfile == owner &&
                            !taskAccess.sessionHidden(owner, id) &&
                            (cleanDraft == null || target.acceptsForkDraft())
                    }
                if (opened && edit != null && session.rewrite === edit && edit.editor.text.toString() == cleanDraft) {
                    session.finishRewrite(edit, handedOff = true)
                } else if (!opened && state.current === session) {
                    state.hint = "分支已创建。草稿保留在原会话，请在对话列表中核对。"
                }
                opened
            },
            onFailure = { error ->
                if (state.logged && state.authGeneration == auth && state.current === session) {
                    if (error is ApiException && error.httpCode == 401) handle401(auth) else state.hint = parallelError(error)
                }
            },
        )
    }

    fun startFork(
        message: ChatMsg,
        initialDraft: String? = null,
    ) {
        val origin = session.locateHistoryMessage(message)
        val edit = session.rewrite?.takeIf { initialDraft != null }
        val profile = session.botProfile
        val owner = profile?.let(taskAccess::owner)
        val grant = taskAccess.routeEpoch
        val permitted = profile?.let { sprint.captureSessionRecheck(it, session.knownSessionKeys()) }
        val observed = session.appliedHistory

        fun current() =
            origin != null &&
                origin.belongsTo(session) &&
                origin.hasCandidate(session) &&
                profile != null &&
                owner != null &&
                state.current === session &&
                taskAccess.routeEpoch == grant &&
                permitted?.invoke() == true &&
                taskAccess.retains(owner, session.sessionId) &&
                taskAccess.retains(owner, session.historySessionId) &&
                canChat(profile) &&
                canEditTarget(session) &&
                isPrivateAuthorityContract(chatContracts[profile]) &&
                session.appliedHistory == observed &&
                !session.stale &&
                !session.running &&
                !session.directoryLegacy &&
                !session.showingPreview &&
                (
                    initialDraft == null ||
                        edit != null &&
                        edit.message == message &&
                        session.rewrite === edit &&
                        edit.editor.text.toString() == initialDraft &&
                        !edit.submitting
                )

        if (!current()) {
            session.queueNotice = "请先同步原会话，核对分支起点。"
            return
        }
        if (message.role == "user") {
            forkState.open(QuestionFork(message, initialDraft, ::current) { createFork(message, initialDraft, ::current) })
        } else {
            createFork(message, initialDraft, ::current)
        }
    }
    QuestionForkHost(forkState)

    fun showForkComparison() {
        val id = forkContext ?: return
        forkAction.leave()
        workspace = HermesWorkspace.Plans(ParallelRoute.Context(id), session.botProfile)
    }

    fun canPrepareInquiry(
        question: ScheduledInquiry,
        auth: Int,
    ): Boolean =
        state.logged &&
            auth == state.authGeneration &&
            !minimal &&
            canChat(question.profile) &&
            !taskAccess.sessionHidden(question.profile, question.session) &&
            !workspaces.forProfile(question.profile).cannotReadRun(question.jobId, question.session) &&
            groups.roomForDraft(state.privateDraftSlot(question.profile)) == null

    fun openScheduledInquiry(
        question: ScheduledInquiry,
        auth: Int,
        returnTo: String?,
    ): Boolean {
        if (!canPrepareInquiry(question, auth)) return false
        val target = question.profile
        val editor = state.composerFor(target)
        if (groups.roomForDraft(editor.composerSlot) != null || !canEditTarget(editor)) return false
        val placement = editor.prepareInquiry(question, accountKey, prefs)
        if (placement == InquiryDestination.Unavailable) return false
        botPreferences.select(target)
        nextProfile = target
        state.nextBot = target
        state.openComposer()
        persistence.persist()
        wave2.closeSplit()
        revealDestinationChat()
        navigation.scheduleReturn = returnTo
        return true
    }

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

    var startupModeChecked by remember(state, accountKey, state.authGeneration) { mutableStateOf(false) }
    LaunchedEffect(state.restored, profiles.directoryVerified, usageMode, state.directory.hasResult, state.directory.error) {
        if (!startupModeChecked && state.restored && profiles.directoryVerified) {
            val savedNewChat = prefs.getString("mo_current_editor:$accountKey", null) != null && state.current === state.composer
            if (minimal &&
                navigation.page == HomePage.Chat &&
                initialPage == null &&
                !savedNewChat &&
                inboxState.requestedResult == null &&
                inboxState.requestedPrompt == null &&
                inboxState.requestedGroupAction == null &&
                inboxState.requestedLocation == null &&
                inboxState.openResult == null
            ) {
                if (!state.directory.hasResult &&
                    state.directory.error == null &&
                    state.current === state.composer &&
                    !state.composer.hasComposerDraft
                ) {
                    return@LaunchedEffect
                }
                chooseRecentPrivate()
            }
            startupModeChecked = true
        }
    }
    LaunchedEffect(
        state.logged,
        state.queueRestoreReady,
        startupModeChecked,
        state.currentKey,
        state.composer.botProfile,
        state.composer.hasComposerDraft,
    ) {
        if (startupModeChecked || state.composer.hasComposerDraft) savePhoneEditor()
    }
    val openedAtInteraction = remember(dashboardAccount) { activity.lastInteractionAt }
    LaunchedEffect(
        dashboardAccount,
        state.logged,
        state.queueRestoreReady,
        state.currentKey,
        state.current.botProfile,
        profiles.directoryVerified,
        profiles.directoryDenied,
        foreground,
    ) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val handoff = account.startupHandoff ?: return@LaunchedEffect
        if (!state.logged ||
            activity.dashboard.account !== account ||
            api.phone?.identity?.userId != handoff.home ||
            activity.lastInteractionAt != openedAtInteraction ||
            startupProfiles?.phonePreviewEpoch(handoff.bot) != handoff.previewEpoch ||
            foreground != Lifecycle.State.RESUMED ||
            !resultCoordinator.resultLock.unlocked()
        ) {
            account.startupHandoff = null
            return@LaunchedEffect
        }
        if (!state.queueRestoreReady || state.current !== session) return@LaunchedEffect
        if (state.current === state.composer && state.current.botProfile == null && !profiles.directoryDenied) {
            return@LaunchedEffect
        }
        account.startupHandoff = null
        val (_, readingApplied) =
            applyPhoneStartupHandoff(
                handoff = handoff,
                accountKey = accountKey,
                current = state.current,
                isComposer = state.current === state.composer,
                canDisplay = { bot ->
                    bot != null &&
                        canDisplayProfile(bot) &&
                        bot in
                        api.nativeGateway.knownDirectory
                            ?.profiles
                            .orEmpty() &&
                        !sprint.isDirectoryDenied(bot)
                },
                sessionDenied = { target ->
                    isSessionDenied(target) ||
                        target.knownSessionKeys().any { it in personalAccess.pending || taskAccess.sessionHidden(target.botProfile, it) } ||
                        roomSlot(target)?.let(groups::roomForDraft) != null
                },
            )
        if (readingApplied) saveReadingPositionNow(state.current)
    }
    LaunchedEffect(dashboardAccount, startupModeChecked, profiles.directoryVerified) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val destination = account.taskDestination ?: return@LaunchedEffect
        if (!startupModeChecked || !profiles.directoryVerified || activity.dashboard.account !== account) return@LaunchedEffect
        account.taskDestination = null
        val profile = destination.owner.profile
        val sid = destination.sessionId
        val owner = taskAccess.owner(profile)
        if (owner == null ||
            owner.account != destination.owner.account ||
            !taskAccess.retains(owner, sid) ||
            navigation.workspace != null ||
            navigation.overlay != null ||
            !scheduleNavigation.canLeavePane() ||
            !scheduleNavigation.canLeaveWorkspace() ||
            inboxState.requestedResult != null ||
            inboxState.requestedPrompt != null ||
            inboxState.openResult != null
        ) {
            state.hint = "未打开原任务。请在动态中重新选择。"
            return@LaunchedEffect
        }
        val opened =
            openWorkspaceSession(sid, profile = profile, sourceHint = if (destination.scheduled) "cron" else null) { target, entry ->
                taskAccess.retains(owner, sid) &&
                    target.botProfile == profile &&
                    !isSessionDenied(target) &&
                    !target.previewUnavailable &&
                    entry?.allKnownKeys()?.none { taskAccess.sessionHidden(profile, it) } != false
            }
        if (!opened) state.hint = "无法核对原任务。请在动态中刷新。"
    }
    LaunchedEffect(navigation.page, workspace) {
        val listVisible = navigation.page == HomePage.Messages || navigation.page == HomePage.History
        val activityVisible = (workspace as? HermesWorkspace.Directory)?.tab == HomeTab.Activity
        directoryPolling.drawer(listVisible && workspace == null || activityVisible || drawer.isOpen)
    }

    fun evictDeletedSessions(
        profile: String,
        deletedIds: Set<String>,
    ) {
        if (deletedIds.isEmpty()) return
        val qualifiedIds = deletedIds.mapTo(mutableSetOf()) { profileSessionKey(profile, it) }
        val deleteForkChildKeys = currentForkChildKeys()
        val deleteForkParents = currentForkParentMap()
        val combinedEntries = state.directory.sessions() + currentArchivedEntries()
        val (mixedMatches, matches) =
            state.sessions.values
                .filter {
                    !it.placeholderSid &&
                        it.botProfile == profile &&
                        (
                            it.sessionId in deletedIds ||
                                it.storedSessionId in deletedIds ||
                                it.confirmedRealSid in deletedIds ||
                                it.historySessionId in deletedIds
                        )
                }.partition {
                    it.crossesForkBoundary(deleteForkChildKeys, combinedEntries, deleteForkParents) ||
                        (
                            it.writePolicy == SessionWritePolicy.PendingSourceVerification &&
                                listOfNotNull(
                                    it.sessionId?.takeIf(String::isNotBlank),
                                    it.storedSessionId?.takeIf(String::isNotBlank),
                                    it.confirmedRealSid?.takeIf(String::isNotBlank),
                                ).distinct().size > 1
                        )
                }
        if (matches.any { it.key == state.currentKey }) newChat()
        matches.forEach { doomed ->
            state.turnExecution.invalidateAndCancel(doomed)
            doomed.subagentWatchJob?.cancel()
            doomed.saveComposer(ComposerQueue(), "", emptyList())
            state.sessions.remove(doomed.key)
            state.order.remove(doomed.key)
        }
        mixedMatches.forEach { mixed ->
            mixed.applyQuarantinedWritePolicy()
            mixed.clearUnavailableHistory(state.turnExecution)
        }
        state.appScope.launch {
            qualifiedIds.forEach { localSearch.forget(it) }
        }
        historyLoader.evictSessions(qualifiedIds)
        clearSearchMatchesForKeys(qualifiedIds, (matches + mixedMatches).map { it.key }.toSet())
        qualifiedIds.forEach { qualified ->
            sprint.evictParentSession(qualified)
            organization.forget(qualified, deleteForkChildKeys)
            ListeningQueue.forgetSession(accountKey, qualified)
            resultInbox.forget { it.belongsToSession(qualified) }
        }
        deletedIds.forEach { deletedId ->
            archives.forget(profile, deletedId)
            readingPositions.save(profile, deletedId, null)
        }
        wave2.removeDeletedSessionArtifacts(profile, deletedIds)
        parity.artifactTracker.removeSessions(api.origin.toString(), profile, deletedIds)
        directoryPolling.changed(profile)
        persistence.persist(sync = mixedMatches.isNotEmpty())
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
                    evictDeletedSessions(profile, removed)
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
            pendingSwitch != null ||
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
                                sessionQuery.titleUpdates.confirmed(profile, physicalId, updatedTitle)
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
                    select = ::selectSavedServer,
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
                    val snapshot = resultAccess.reads.snapshot(directIndex.findLocalSession(routed, state.sessions.values), routed, resultAccess::canPresentResult)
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
            val totals = if (widget || showFeed || needsDrawerCounts) inboxUnread(feed, markers, resultAccess.resultEntries) else UnreadSnapshot()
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
            var handoffHistory by remember(navigation, uiAuth, dashboardAccount) { mutableStateOf<ForegroundHandoffItem?>(null) }
            LaunchedEffect(navigation.page) {
                if (navigation.page != HomePage.History) handoffHistory = null
            }

            fun navigateForegroundHandoff(
                subject: MobileGrantSubject,
                expectedSessionEpoch: Long,
                displayed: ForegroundHandoffItem? = null,
                openDraft: Boolean = false,
            ) {
                val account = dashboardAccount ?: return
                if (!handoffAccountReady() ||
                    activity.lifecycle.currentState != Lifecycle.State.RESUMED ||
                    !resultCoordinator.resultLock.unlocked() ||
                    !canShowHandoff(subject.botProfile)
                ) {
                    return
                }
                val item = readForegroundHandoff(ctx, account, subject.botProfile, parity.mobileGrantStore, parity.mobileCoordinator)
                val alreadyInChat = navigation.page == HomePage.Chat && workspace == null
                val destination =
                    item?.destination(
                        subject,
                        expectedSessionEpoch,
                        session.botProfile,
                        handoffPrivateChat(),
                        System.currentTimeMillis(),
                        displayed,
                    )
                if (destination == null) {
                    Toast.makeText(ctx, "手机请求状态已变化，请查看当前的待处理列表", Toast.LENGTH_SHORT).show()
                    return
                }
                if (alreadyInChat &&
                    destination == ForegroundHandoffDestination.CURRENT_CHAT &&
                    drawer.currentValue == DrawerValue.Closed &&
                    wave2.splitState.activePane == null
                ) {
                    return
                }
                if (state.current !== session ||
                    !canChangeTab() ||
                    hasPendingReview() ||
                    navigation.overlay != null ||
                    parity.review != null ||
                    parity.stopRequest != null ||
                    parity.commandPaletteController.visible ||
                    parity.errorRecoveryController.activeReport != null ||
                    scheduleNavigation.sidePanelOpen ||
                    multiSelectDeleteMode ||
                    inboxState.requestedPrompt != null ||
                    inboxState.requestedGroupAction != null ||
                    inboxState.effectiveRequestedRooms(minimal) != null ||
                    (workspace != null && !navigation.atRoot) ||
                    navigation.page !in setOf(HomePage.Chat, HomePage.Messages, HomePage.History)
                ) {
                    Toast.makeText(ctx, "请先完成当前操作，再到会话列表查看手机请求", Toast.LENGTH_LONG).show()
                    return
                }
                if (navigation.page == HomePage.Chat) saveReadingPositionNow(session)
                if (openDraft) {
                    if (displayed != null &&
                        workspace == null &&
                        navigation.page == HomePage.History &&
                        handoffHistory?.subject?.matches(subject) == true &&
                        handoffHistory?.sessionEpoch == expectedSessionEpoch &&
                        displayed.privateRows(currentFeed).isEmpty()
                    ) {
                        openBotDraft(subject.botProfile, uiAuth)
                    }
                    return
                }
                forkAction.leave()
                wave2.closeSplit()
                scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
                when (destination) {
                    ForegroundHandoffDestination.CURRENT_CHAT -> revealDestinationChat()
                    ForegroundHandoffDestination.PRIVATE_HISTORY -> {
                        handoffHistory = item
                        navigation.selectTab(HomeTab.Conversations, null)
                        navigation.page = HomePage.History
                    }
                }
            }

            fun openForegroundHandoff(
                subject: MobileGrantSubject,
                expectedSessionEpoch: Long,
            ) = navigateForegroundHandoff(subject, expectedSessionEpoch)

            BindMobileHandoffNotifications(
                activity,
                dashboardAccount,
                state,
                inboxState.noticeOpenings,
                ready = { profiles.directoryVerified && !profiles.directoryDenied && state.queueRestoreReady },
                onOpen = ::openForegroundHandoff,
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
                    onOpenMobileHandoff = { if (activityAvailable()) navigateForegroundHandoff(it.subject, it.sessionEpoch, it) },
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
                    resultAccess.reads = resultAccess.reads,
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
                val historyScope = handoffHistory?.takeIf { navigation.page == HomePage.History }
                val historyFilter =
                    historyScope?.let { target ->
                        mobileHandoffs.firstOrNull { it.subject.matches(target.subject) && it.sessionEpoch == target.sessionEpoch }
                    }
                val filterVisible = historyScope != null && (historyFilter != null || rememberHandoffVisibility(resultCoordinator.resultLock))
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
                            RecheckConversations()
                            if (workspace == null && historyScope != null && historyFilter == null) {
                                if (filterVisible) {
                                    HandoffHistoryFilter(if (filterAllowed) historyScope.botLabel(botFilterOptions) else null) {
                                        handoffHistory = null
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
                                                { navigateForegroundHandoff(item.subject, item.sessionEpoch, item, openDraft = true) }
                                            } else {
                                                null
                                            },
                                    ) {
                                        if (historyFilter != null) {
                                            handoffHistory = null
                                        } else {
                                            navigateForegroundHandoff(item.subject, item.sessionEpoch, item)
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
                                    local = ::openSearchResult,
                                    remote = ::openRemoteSearchResult,
                                    search = sessionQuery,
                                    canListSessions = ::canListSessions,
                                    denied = taskAccess::sessionHidden,
                                ),
                                initialSearch = requestedHistorySearch,
                                onInitialSearch = { if (requestedHistorySearch === it) requestedHistorySearch = null },
                                onBack = {
                                    val prior = historySearchOrigin
                                    historySearchOrigin = null
                                    if (prior != null && taskAccess.active && prior.host === navigation) {
                                        navigation.page = prior.page
                                        workspace = prior.workspace
                                        navigation.managementPage.value = prior.managementPage
                                        parity.commandPaletteController.resumeResults()
                                    } else {
                                        navigation.page = HomePage.Messages
                                    }
                                },
                                earlierMessageSearch = earlierMessageSearchHost,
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
                            pendingActivityCount = inboxItems.size + resultCoordinator.drawerCounts.unreadResultCount + mobileHandoffs.sumOf { it.count },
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
                    onSearchHit = ::openSearchResult,
                    organization = organization,
                    shelfVisible = resultCoordinator::shelfVisible,
                    canDisplayProfile = ::canListSessions,
                    resultCoordinator.drawerCounts = resultCoordinator.drawerCounts,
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
                    remoteSearch = sessionQuery,
                    earlierMessageSearch = earlierMessageSearchHost,
                    isOffline = !networkOnline || networkRestricted,
                    onRemoteSearchHit = ::openRemoteSearchResult,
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
                                onOpenBranches = ::showForkComparison,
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
                        var parameterMenu by remember(session.key, activeChatProfile, modelGrant, uiAuth, minimal) {
                            mutableStateOf<SessionMenu?>(null)
                        }
                        DisposableEffect(session.key, activeChatProfile, uiAuth, isPrivateAuthority, minimal) {
                            onDispose {
                                if (sprint.contextSessionKey == session.key) sprint.contextSessionKey = null
                                if (sprint.pendingModelConfirmFor(session) != null) sprint.clearPendingModelConfirm()
                            }
                        }
                        val openModelParameters: (() -> Unit)? =
                            if (!minimal &&
                                activeParamState?.canSwitchModel == true &&
                                activeChatProfile != null &&
                                session.sessionId != null
                            ) {
                                {
                                    sprint.parameterErrors.remove(session.key)
                                    parameterMenu = SessionMenu.Models
                                }
                            } else {
                                null
                            }
                        val openContextUsage: (() -> Unit)? =
                            if (!minimal && activeContextSummary != null && activeChatProfile != null && session.sessionId != null) {
                                {
                                    sprint.contextSessionKey = session.key
                                    sprint.refreshContextSummary(session, activeChatProfile, uiAuth, ::handle401)
                                }
                            } else {
                                null
                            }
                        val toggleFastMode: (() -> Unit)? =
                            if (!minimal &&
                                isPrivateAuthority &&
                                activeParamState?.canToggleFast == true
                            ) {
                                {
                                    val currentlyFast = activeParamState.serviceTier.equals("fast", ignoreCase = true)
                                    sprint.toggleFastMode(
                                        session = session,
                                        profile = activeChatProfile,
                                        enable = !currentlyFast,
                                        authGen = uiAuth,
                                        onHint = { session.queueNotice = it },
                                        onUnauthorized = ::handle401,
                                    )
                                }
                            } else {
                                null
                            }
                        val compactActiveSession: (() -> Unit)? =
                            if (!minimal &&
                                isPrivateAuthority &&
                                session.sessionId != null &&
                                activeParamState?.visible == true &&
                                activeContextSummary != null
                            ) {
                                {
                                    sprint.compactSession(
                                        session = session,
                                        profile = activeChatProfile,
                                        authGen = uiAuth,
                                        onSuccess = {
                                            historyLoader.requestSessionHistory(session, force = true)
                                            directoryPolling.changed(activeChatProfile)
                                            sprint.refreshContextSummary(session, activeChatProfile, uiAuth, ::handle401)
                                        },
                                        onHint = { session.queueNotice = it },
                                        onUnauthorized = ::handle401,
                                    )
                                }
                            } else {
                                null
                            }
                        val controlRoute = taskAccess.routeEpoch
                        val controlTarget = taskAccess.locate(session)
                        val reviewSessionControl =
                            rememberSessionControlReview(
                                session = session,
                                auth = uiAuth,
                                route = controlRoute,
                                parameters = { sprint.sessionParameters[session.key] },
                                authorized = {
                                    activeChatProfile != null &&
                                        state.current === session &&
                                        state.logged &&
                                        state.authGeneration == uiAuth &&
                                        taskAccess.routeEpoch == controlRoute &&
                                        taskAccess.actionable(controlTarget) === session &&
                                        botPreferences.activeMode != UsageMode.Minimal &&
                                        navigation.page == HomePage.Chat &&
                                        canChat(activeChatProfile) &&
                                        session.controlsAvailable(activeChatProfile) &&
                                        sprint.compactingSessionKey == null &&
                                        !isSessionDenied(session)
                                },
                                toggleFast = toggleFastMode,
                                compact = compactActiveSession,
                            )
                        val sessionChoices =
                            if (!minimal &&
                                activeChatProfile != null &&
                                session.sessionId == null &&
                                currentRoom == null &&
                                showVerifiedHistory
                            ) {
                                rememberFirstTurnChoices(
                                    state,
                                    session,
                                    activeChatProfile,
                                    isPrivateAuthority || readableCatalog != null,
                                    activeChatRuntimeSummary,
                                    sprint,
                                    wave2.hermesFeatures(api),
                                    profiles,
                                    uiAuth,
                                    networkRevision,
                                    ::handle401,
                                    issue = modelRouteIssue ?: capabilitySnapshots[activeChatProfile]?.runtimeIssue,
                                    recheck = { recheckModelChoices(activeChatProfile, uiAuth) },
                                    optimisticSnapshot = lastKnownModel,
                                    routeLoading = activeRouteLoading,
                                )
                            } else if (!minimal &&
                                activeChatProfile != null &&
                                activeParamState?.visible == true
                            ) {
                                val knownParams =
                                    sprint.sessionParameters[session.key]?.takeIf {
                                        isPrivateAuthority ||
                                            readableCatalog != null
                                    }
                                val hydratingSessionChoices =
                                    resolveExistingChatHydrating(
                                        hasKnownParams = knownParams != null,
                                        hasCatalog = readableCatalog != null,
                                        availability = activeChoiceAvailability,
                                    )
                                SessionChoiceControls(
                                    state = activeParamState,
                                    preferences = sprint.modelSettings(session, activeChatProfile),
                                    menu = parameterMenu,
                                    catalog = readableCatalog,
                                    localLibrary =
                                        if (parameterMenu == SessionMenu.Models && readableCatalog != null) {
                                            sprint.modelLibrary(activeChatProfile, uiAuth)
                                        } else {
                                            null
                                        },
                                    catalogWatch =
                                        if (parameterMenu == SessionMenu.Models && activeParamState.canSwitchModel) {
                                            sprint.modelCatalogWatch(activeChatProfile, uiAuth, wave2.hermesFeatures(api), ::handle401)
                                        } else {
                                            null
                                        },
                                    summary = activeContextSummary,
                                    busy = !session.choiceAvailable(activeChatProfile),
                                    compacting = sprint.compactingSessionKey == session.key,
                                    loading = sprint.modelCatalogLoading[activeChatProfile] == true,
                                    hydrating = hydratingSessionChoices,
                                    error = sprint.parameterErrors[session.key] ?: sprint.modelCatalogErrors[activeChatProfile],
                                    pending = pendingChoice?.takeIf { isPrivateAuthority },
                                    recheck = {
                                        recheckModelChoices(activeChatProfile, uiAuth)
                                        if (state.logged &&
                                            state.authGeneration == uiAuth &&
                                            state.current === session &&
                                            (session.botProfile ?: profiles.directory?.defaultProfile) == activeChatProfile &&
                                            !isSessionDenied(session) &&
                                            modelRouteIssue == null &&
                                            profiles.directoryVerified &&
                                            canChat(activeChatProfile)
                                        ) {
                                            sprint.loadModelCatalog(activeChatProfile, uiAuth, force = true, onUnauthorized = ::handle401)
                                        }
                                    },
                                    notice = sprint.parameterErrors[session.key],
                                    checkChoice = {
                                        requestExplicitControlAttach(activeChatProfile)
                                        choiceRecheck++
                                    },
                                    confirmation = sprint.pendingModelConfirmFor(session),
                                    open = { target ->
                                        sprint.parameterErrors.remove(session.key)
                                        when (target) {
                                            SessionMenu.Models -> {
                                                if (openModelParameters != null) {
                                                    openModelParameters()
                                                } else if (readableCatalog != null) {
                                                    parameterMenu = SessionMenu.Models
                                                }
                                            }
                                            SessionMenu.Reasoning -> {
                                                parameterMenu = target
                                                if (activeParamState.reasoningEffort == null) {
                                                    requestExplicitControlAttach(activeChatProfile)
                                                    choiceRecheck++
                                                }
                                            }
                                            SessionMenu.Usage -> {
                                                parameterMenu = target
                                                sprint.refreshContextSummary(session, activeChatProfile, uiAuth, ::handle401)
                                            }
                                        }
                                    },
                                    retry = {
                                        sprint.loadModelCatalog(
                                            activeChatProfile,
                                            uiAuth,
                                            force = true,
                                            onUnauthorized = ::handle401,
                                        )
                                    },
                                    dismiss = { parameterMenu = null },
                                    selectModel = { provider, model ->
                                        sprint.selectSessionModel(session, activeChatProfile, provider, model, uiAuth, ::handle401)
                                    },
                                    selectEffort = { level ->
                                        sprint.selectSessionReasoning(session, activeChatProfile, level, uiAuth, ::handle401)
                                    },
                                    toggleFast =
                                        if (toggleFastMode != null && session.controlsAvailable(activeChatProfile)) {
                                            {
                                                parameterMenu = null
                                                reviewSessionControl(SlashCommandId.Fast, null)
                                            }
                                        } else {
                                            null
                                        },
                                )
                            } else {
                                null
                            }
                        BindSessionModelCommands(parity, state, session, activeChatProfile, profiles, sessionChoices, uiAuth)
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
                            send(session, text, fromEditor = true, rememberInput = true)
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
                                        send(session, text, fromEditor = true)
                                    }
                                },
                                onUnauthorized = ::handle401,
                            )
                        var subagentRequest by remember(session, uiAuth, session.accessRevision) {
                            mutableStateOf<SubagentReadingRequest?>(null)
                        }
                        val panelContent: @Composable (SplitSecondaryPane, () -> Unit) -> Unit = { pane, closePane ->
                            when (pane) {
                                SplitSecondaryPane.KANBAN -> {
                                    val paneScope = rememberCoroutineScope()
                                    val visible by rememberUpdatedState(LocalPaneBackEnabled.current)
                                    ParityKanbanSplitPane(
                                        wave2 = wave2,
                                        uiAuth = uiAuth,
                                        authorizedBots = authorizedBotPairs,
                                        isSplitSecondary = true,
                                        onBack = closePane,
                                        onQuoteToChat = { quote ->
                                            if (paneScope.isActive &&
                                                visible &&
                                                drawer.currentValue == DrawerValue.Closed &&
                                                drawer.targetValue == DrawerValue.Closed
                                            ) {
                                                addKanbanQuote(null, session, quote, taskAccess.resolve(controlTarget) === session)
                                            }
                                        },
                                        onUnauthorized = ::handle401,
                                    )
                                }
                                SplitSecondaryPane.ANALYTICS -> {
                                    val splitMetrics =
                                        SessionLiveMetrics(
                                            model =
                                                activeParamState?.model?.ifBlank { null }
                                                    ?: activeContextSummary?.model?.ifBlank { null },
                                            activeProfile = activeChatProfile ?: primaryBot,
                                            reasoningEffort = activeParamState?.reasoningEffort,
                                            cacheReadTokens = activeContextSummary?.cacheReadTokens,
                                            cacheHitRate = activeParamState?.promptCacheHitPercent?.let { it / 100.0 },
                                            contextUsedTokens = activeContextSummary?.knownUsedTokens,
                                            contextWindowTokens = activeContextSummary?.maxTokens?.takeIf { it > 0 },
                                            contextEstimated = activeContextSummary?.estimated == true,
                                            tokensPerSecond = activeContextSummary?.tokensPerSecond,
                                        )
                                    ParityAnalyticsSplitPane(
                                        wave2 = wave2,
                                        profile = activeChatProfile ?: primaryBot,
                                        uiAuth = uiAuth,
                                        online = profiles.directoryVerified,
                                        isSplitPane = true,
                                        onBack = closePane,
                                        onUnauthorized = ::handle401,
                                        accountKey = accountKey,
                                        authorizedBots = authorizedBotPairs,
                                        liveMetrics = splitMetrics,
                                    )
                                }
                                SplitSecondaryPane.ROUTINES_INBOX ->
                                    ParityRoutinesInboxSplitPane(
                                        sprint = sprint,
                                        authorizedBots = authorizedBotPairs,
                                        avatars = profiles.avatars,
                                        uiAuth = uiAuth,
                                        online = profiles.directoryVerified,
                                        isSplitSecondary = true,
                                        onBack = closePane,
                                        onContinueInChat = sessionNavigation::continueRoutineInChat,
                                        onUnauthorized = ::handle401,
                                    )
                                SplitSecondaryPane.SUBAGENT -> {
                                    if (currentRoom == null &&
                                        showVerifiedHistory &&
                                        !session.previewUnavailable &&
                                        activeChatProfile != null &&
                                        !isSessionDenied(session)
                                    ) {
                                        val profile = activeChatProfile
                                        val parent = session.sessionId ?: session.key

                                        fun stillCurrent() =
                                            state.authGeneration == uiAuth &&
                                                state.logged &&
                                                state.current === session &&
                                                canDisplayProfile(profile) &&
                                                !isSessionDenied(session) &&
                                                !historyLoader.crossesForkBoundary(session) &&
                                                parent == (session.sessionId ?: session.key) &&
                                                !session.previewUnavailable
                                        CompositionLocalProvider(
                                            LocalSubagentControlClient provides subagentControlClient,
                                            LocalTeammateTargetOpener provides { wait ->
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
                                        ) {
                                            SubagentHistoryPane(
                                                request = subagentRequest,
                                                consumeRequest = { subagentRequest = null },
                                                session = session,
                                                access = taskAccess,
                                                profile = profile,
                                                roster = splitSubagentRoster,
                                                worktrees = splitWorktrees,
                                                controller = sprint,
                                                sessionActions = null,
                                                btwExchanges =
                                                    if (isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList(),
                                                onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
                                                backgroundTasks =
                                                    if (isPrivateAuthority) {
                                                        wave2.backgroundTasksBySession[session.key].orEmpty()
                                                    } else {
                                                        emptyList()
                                                    },
                                                onDismissBackgroundTask = { taskId -> wave2.dismissBackgroundTask(session.key, taskId) },
                                                load = { part ->
                                                    if (stillCurrent() &&
                                                        part.childSessionId?.let { !taskAccess.sessionHidden(profile, it) } == true
                                                    ) {
                                                        sprint.loadSubagentThread(profile, parent, part, uiAuth, ::handle401)
                                                    }
                                                },
                                                page = { sid, offset ->
                                                    if (stillCurrent()) {
                                                        historyLoader
                                                            .loadHistoryPage(
                                                                profileSessionKey(profile, sid),
                                                                offset,
                                                                pagination = session,
                                                                stillCurrent = ::stillCurrent,
                                                            ).takeIf { stillCurrent() }
                                                    } else {
                                                        null
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                                SplitSecondaryPane.CRON -> {
                                    val splitCronProfile = scheduleProfile ?: primaryBot
                                    if (splitCronProfile != null) {
                                        val splitCronClient =
                                            remember(api, verifiedRoutes, splitCronProfile, authorizedCronRoomWires) {
                                                api.scheduledTasks(
                                                    profile = splitCronProfile,
                                                    grant = { profiles.profileGrant(splitCronProfile) },
                                                    authorizedRoomDeliveries = { authorizedCronRoomWires },
                                                )
                                            }
                                        ScheduledTasksScreen(
                                            scheduleNavigation = scheduleNavigation,
                                            client = splitCronClient,
                                            onBack = closePane,
                                            onUnauthorized = { handle401(uiAuth) },
                                            cache = workspaces.forProfile(splitCronProfile),
                                            drafts = scheduledDrafts,
                                            executionBot = splitCronProfile,
                                            onInquiry = { openScheduledInquiry(it, uiAuth, null) },
                                            cacheForProfile = workspaces::forProfile,
                                            avatars = profiles.avatars,
                                            authorizedBots = authorizedBotPairs,
                                            onLoadMultiBotJobs =
                                                if (authorizedBotPairs.size >= 2) {
                                                    { force, publish ->
                                                        try {
                                                            val res =
                                                                loadMultiBotCronOverview(
                                                                    origin = api.origin,
                                                                    client = api.authenticatedHttpClient,
                                                                    authorizedBots =
                                                                        authorizedBotPairs.filterNot {
                                                                            it.first ==
                                                                                splitCronProfile
                                                                        },
                                                                    cacheForProfile = workspaces::forProfile,
                                                                    force = force,
                                                                    onAvailable = publish,
                                                                )
                                                            Result.success(res)
                                                        } catch (cancelled: CancellationException) {
                                                            throw cancelled
                                                        } catch (error: ApiException) {
                                                            Result.failure(error)
                                                        } catch (error: Exception) {
                                                            Result.failure(error)
                                                        }
                                                    }
                                                } else {
                                                    null
                                                },
                                            clientForProfile = { owner ->
                                                api.scheduledTasks(
                                                    profile = owner,
                                                    grant = { profiles.profileGrant(owner) },
                                                    authorizedRoomDeliveries = { authorizedCronRoomWires },
                                                )
                                            },
                                            hostedGroupTargets = hostedGroupCronTargets,
                                            onLoadCatalog = { owner ->
                                                sprint.loadModelCatalog(owner, uiAuth, force = true, onUnauthorized = ::handle401)
                                            },
                                            catalogForProfile = { owner -> sprint.modelCatalogFor(owner) },
                                            isSplitSecondary = true,
                                        )
                                    }
                                }
                                SplitSecondaryPane.LIBRARY -> {
                                    LaunchedEffect(Unit) { wave2.refreshLibraryArtifacts() }
                                    LibraryArtifactsScreen(
                                        artifacts = accountLibrary.visible,
                                        actions = libraryActions,
                                        isSplitPane = true,
                                        refreshing = state.directory.manualRefreshing,
                                        onRefresh = {
                                            wave2.refreshLibraryArtifacts()
                                            directoryPolling.pull()
                                        },
                                        onBack = closePane,
                                    )
                                }
                            }
                        }
                        val canRefreshPanelContext =
                            isPrivateAuthority && activeChatProfile != null && session.sessionId != null && !session.placeholderSid
                        val panelContextLoading = canRefreshPanelContext && sprint.contextLoading(session.key)
                        ChatSidePanel(
                            scheduleNavigation = scheduleNavigation,
                            owner = "$uiAuth:${session.key}:${currentRoom?.key.orEmpty()}",
                            enabled =
                                !minimal &&
                                    (if (currentRoom == null) showVerifiedHistory else showSessionHistory) &&
                                    wave2.splitState.activePane == null &&
                                    transcriptRequest == null &&
                                    drawer.currentValue == DrawerValue.Closed &&
                                    drawer.targetValue == DrawerValue.Closed &&
                                    workspace == null,
                            panes = availableSplitPanes,
                            secondary = panelContent,
                            contextSummary = activeContextSummary,
                            contextLoading = panelContextLoading,
                            onOpenPanel =
                                if (canRefreshPanelContext && activeChatProfile != null) {
                                    {
                                        sprint.refreshContextSummary(session, activeChatProfile, uiAuth, ::handle401)
                                    }
                                } else {
                                    null
                                },
                            onCompactContextAccepted =
                                compactActiveSession?.let { compact ->
                                    {
                                        val accepted =
                                            activeChatProfile != null &&
                                                state.current === session &&
                                                state.logged &&
                                                state.authGeneration == uiAuth &&
                                                taskAccess.routeEpoch == controlRoute &&
                                                taskAccess.actionable(controlTarget) === session &&
                                                botPreferences.activeMode != UsageMode.Minimal &&
                                                navigation.page == HomePage.Chat &&
                                                canChat(activeChatProfile) &&
                                                session.controlsAvailable(activeChatProfile) &&
                                                sprint.compactingSessionKey == null &&
                                                !isSessionDenied(session)
                                        if (accepted) compact()
                                        accepted
                                    }
                                },
                            compactingContext = sprint.compactingSessionKey == session.key,
                            onOpenUsageAnalytics = { parity.openRoute(ParityRoute.Analytics) },
                            btwExchanges =
                                if (isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList(),
                            onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
                            backgroundTasks =
                                if (isPrivateAuthority) wave2.backgroundTasksBySession[session.key].orEmpty() else emptyList(),
                            onDismissBackgroundTask = { taskId -> wave2.dismissBackgroundTask(session.key, taskId) },
                        ) { sidePanel, panelVisible ->
                            SplitWorkspaceLayout(
                                scheduleNavigation = scheduleNavigation,
                                backEnabled = workspace == null && !drawer.isOpen && !panelVisible && transcriptRequest == null,
                                activePane = wave2.splitState.activePane,
                                availablePanes = availableSplitPanes,
                                secondaryRatio = wave2.splitState.secondaryRatio,
                                composerFocused = wave2.splitState.composerFocused,
                                onSelectPane = { pane -> wave2.selectSplitPane(pane, availableSplitPanes) },
                                onRatioChange = wave2::updateSplitRatio,
                                onResetRatio = wave2::resetSplitRatio,
                                onCloseSplit = wave2::closeSplit,
                                secondarySummaryText = { pane ->
                                    formatSplitPaneCollapsedSummary(
                                        pane = pane,
                                        kanbanSnapshot = wave2.kanbanSnapshot,
                                        subagentRoster = splitSubagentRoster,
                                        routinesUnreadCount = countRoutinesInboxUnread(sprint.routinesSnapshots, verifiedRoutes.toSet()),
                                        libraryCount = accountLibrary.visible.size,
                                        analyticsPeriodDays = wave2.usage.selectedDays(wave2.analyticsOwner(activeChatProfile, uiAuth)),
                                    )
                                },
                                secondaryContent = { pane -> panelContent(pane, wave2::closeSplit) },
                                accountKey = accountKey,
                                manualExpandedOverride = wave2.splitState.manualExpandedOverride,
                                onManualExpandedOverrideChange = wave2::updateSplitManualExpandedOverride,
                            ) {
                                Column(Modifier.fillMaxSize()) {
                                    if (inlineQuestion && firstQuestion != null && sharedContent != null) {
                                        ReadyQuestion(
                                            question = firstQuestion,
                                            destination =
                                                if (directQuestion) {
                                                    shareLocale.questionDestination(shareAccountLabel(), session.botProfile)
                                                } else {
                                                    ShareText.SAVED.localized(shareLocale)
                                                },
                                            add =
                                                if (!directQuestion) {
                                                    null
                                                } else {
                                                    {
                                                        if (canPlaceQuestion(session)) {
                                                            sharedContent.place(firstQuestion, state, session, canEdit = ::canPlaceQuestion)
                                                        }
                                                    }
                                                },
                                            choose = { chooseQuestion = true },
                                            remove = { sharedContent.removeFirstQuestion(firstQuestion) },
                                        )
                                    }
                                    val privateStatus =
                                        if (currentRoom == null && showVerifiedHistory && !session.previewUnavailable) {
                                            val activity =
                                                activeChatProfile?.takeIf(::canDisplayProfile)?.let {
                                                    directoryRouter.identityIndex().sessionActivity(session, state.directory.activities)
                                                }
                                            observationCoordinator.displayStatus(session, activity)
                                        } else {
                                            SessionDisplayStatus.Idle
                                        }
                                    val otherSessionsAttention =
                                        !minimal &&
                                            resultAccess.taskSnapshot.items.any { item ->
                                                item.needsAttention &&
                                                    taskAccess.resolve(item.source.location, sameTurn = true) !== session
                                            }

                                    val menuRevision = session.accessRevision

                                    fun currentChatItem(): SessionSidebarItem? =
                                        if (!state.logged ||
                                            state.authGeneration != uiAuth ||
                                            profiles.loginExpired ||
                                            profiles.directoryDenied ||
                                            !session.matchesChatMenu(state.current, menuRevision) ||
                                            session.botProfile?.let(profiles::avatarGrant) == null ||
                                            isSessionDenied(session) ||
                                            !canListSessions(session.botProfile) ||
                                            currentRoom != null ||
                                            !showVerifiedHistory ||
                                            session.botProfile !in routes
                                        ) {
                                            null
                                        } else {
                                            sessionSidebarItems(
                                                state,
                                                onLocal = {},
                                                onRemote = {},
                                                forkLinks = state.knownForkLinks,
                                                canDisplayProfile = ::canListSessions,
                                                index = directoryRouter.identityIndex(),
                                            ).singleOrNull { it.selected }
                                                ?.takeIf {
                                                    it.targetsHistory(session) &&
                                                        it.allowsSessionAccess(session.botProfile, taskAccess::sessionHidden)
                                                }?.withCurrentChatStatus(editRows)
                                        }
                                    var renaming by remember(
                                        session,
                                        uiAuth,
                                        session.accessRevision,
                                    ) { mutableStateOf<ChatTitleRequest?>(null) }
                                    renaming?.let { request ->
                                        val item = request.current(currentChatItem())
                                        SessionEditDialog(
                                            ChatEdit.Rename,
                                            item,
                                            request.target.physical,
                                            sidebarMutations,
                                            resolveSidebarRowActionPolicy(item, false, sidebarMutations, null),
                                            initialTitle = request.argument,
                                            onSaved = request::clearCommand,
                                            recheck = { review ->
                                                if (renaming !== request || !canChat(session.botProfile)) {
                                                    null
                                                } else {
                                                    request.current(currentChatItem())?.takeIf { current ->
                                                        review.allows(
                                                            current,
                                                            resolveSidebarRowActionPolicy(current, false, sidebarMutations, null),
                                                        )
                                                    }
                                                }
                                            },
                                        ) { renaming = null }
                                    }
                                    if (transcriptRequest?.tool != TranscriptTool.Share) {
                                        val renameItem = currentChatItem()
                                        val renamePolicy = resolveSidebarRowActionPolicy(renameItem, false, sidebarMutations, null)
                                        val renameKey = renameItem?.let(::resolveSidebarPhysicalSessionId)
                                        val renameTitleAction: (suspend (String) -> Result<Unit>)? =
                                            if (currentRoom == null &&
                                                showVerifiedHistory &&
                                                renameItem != null &&
                                                renameKey != null &&
                                                renamePolicy.canRename &&
                                                sidebarMutations.onRename != null
                                            ) {
                                                { newTitle ->
                                                    saveChatTitle(renameItem, currentChatItem(), sidebarMutations, newTitle)
                                                }
                                            } else {
                                                null
                                            }
                                        val visibleChatTitle =
                                            currentRoom?.name
                                                ?: session.visiblePrivateTitle(
                                                    showVerifiedHistory,
                                                    LocalResources.current,
                                                )
                                        TopBar(
                                            title = visibleChatTitle,
                                            instance = currentInstanceName,
                                            minimal = minimal,
                                            onSearch = ::openSearch,
                                            searchController = parity.commandPaletteController,
                                            renameSessionKey =
                                                listOf(
                                                    session,
                                                    uiAuth,
                                                    menuRevision,
                                                    renameKey,
                                                    renameKey?.first?.let(profiles::avatarGrant),
                                                ),
                                            renamePause = renamePolicy.shelfIssue.renamePause(),
                                            renameTitle = renameItem?.title,
                                            retainRename = {
                                                val owner = ChatMenuTarget(renameItem, sidebarMutations.retainEdit)
                                                val retained = { owner.accepts(currentChatItem()) }
                                                retained
                                            },
                                            onRenameTitle = renameTitleAction,
                                            botIdentity = {
                                                if (!minimal && currentRoom == null && showVerifiedHistory && !session.previewUnavailable) {
                                                    activeChatProfile?.takeIf(::canDisplayProfile)?.let { bot ->
                                                        AgentAvatarLongPressTarget(
                                                            profileId = bot,
                                                            size = 34.dp,
                                                            onClick = { parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(bot)) },
                                                            onLongPress = {
                                                                parity.openChatOverlay(
                                                                    ParityChatOverlay.AgentQuickPanel(bot),
                                                                )
                                                            },
                                                            modifier = Modifier.size(48.dp).testTag("chat-bot-avatar"),
                                                            contentDescription =
                                                                LocalHermesLocale.current
                                                                    .mobileGrantLabels
                                                                    .openPartnerQuickActions,
                                                            bitmap = profiles.avatars[bot],
                                                            working = privateStatus == SessionDisplayStatus.Thinking,
                                                        )
                                                    }
                                                }
                                            },
                                            botLabel =
                                                if (showSessionHistory && (currentRoom == null || groups.canReadRoom(currentRoom))) {
                                                    (currentRoom?.profile ?: activeChatProfile)?.takeIf(::canDisplayProfile)?.let { bot ->
                                                        profiles.summaries[bot]?.label?.takeIf(String::isNotBlank) ?: bot
                                                    }
                                                } else {
                                                    null
                                                },
                                            execution =
                                                when {
                                                    !showSessionHistory -> null
                                                    currentRoom == null -> privateStatus
                                                    !groups.canReadRoom(currentRoom) -> null
                                                    groups.history(currentRoom).actions.any { it.kind == "approval" } ->
                                                        SessionDisplayStatus.NeedsConfirmation
                                                    currentGroupWorking -> SessionDisplayStatus.Thinking
                                                    else -> null
                                                },
                                            otherSessionsAttention = otherSessionsAttention,
                                            onOpenSidebar = openSidebar,
                                            onBackToMessages =
                                                when {
                                                    wave2.splitState.activePane != null -> (
                                                        {
                                                            if (!scheduleNavigation.backInPane()) wave2.closeSplit()
                                                        }
                                                    )
                                                    navigation.canReturnFromChat(minimal) -> ::backToMessages
                                                    else -> null
                                                },
                                            splitOpen = wave2.splitState.activePane != null,
                                            onToggleSplit =
                                                if (splitWindowAllowed && availableSplitPanes.isNotEmpty()) {
                                                    { if (scheduleNavigation.canLeavePane()) wave2.toggleSplit(availableSplitPanes) }
                                                } else {
                                                    null
                                                },
                                            overflow = { showSplitInMenu ->
                                                if (minimal) {
                                                    MinimalConversationMenu(::newChat, ::navigateTab, ::openDirectory)
                                                } else {
                                                    key(uiAuth, session.key, currentRoom?.key, session.accessRevision, activeChatProfile) {
                                                        ChatOverflowMenu(
                                                            onNewChat = ::newChat,
                                                            onDirectory = ::openDirectory,
                                                            onRecents = openSidebar,
                                                            splitOpen = wave2.splitState.activePane != null,
                                                            onToggleSplit =
                                                                if (showSplitInMenu &&
                                                                    splitWindowAllowed &&
                                                                    availableSplitPanes.isNotEmpty()
                                                                ) {
                                                                    {
                                                                        if (scheduleNavigation.canLeavePane()) {
                                                                            wave2.toggleSplit(
                                                                                availableSplitPanes,
                                                                            )
                                                                        }
                                                                    }
                                                                } else {
                                                                    null
                                                                },
                                                            bubbleOpen = SessionBubbleHost.current?.session === session,
                                                            onBubble =
                                                                if (currentRoom != null || dashboardAccount == null) {
                                                                    null
                                                                } else {
                                                                    rememberBubbleAction(
                                                                        activity,
                                                                        state,
                                                                        session,
                                                                        preference = botPreferences::runningInput,
                                                                        allowed = { s ->
                                                                            state.logged &&
                                                                                state.authGeneration == uiAuth &&
                                                                                activity.dashboard.account === dashboardAccount &&
                                                                                canChat(s.botProfile) &&
                                                                                canEditTarget(s) &&
                                                                                !isSessionDenied(s) &&
                                                                                s.projectStart == null &&
                                                                                s.pendingInquiry == null &&
                                                                                roomSlot(s)?.let(groups::roomForDraft) == null
                                                                        },
                                                                        send = { s, text ->
                                                                            deliverBubbleText(
                                                                                s,
                                                                                text,
                                                                                botPreferences.runningInput(),
                                                                                steer = { turn, card ->
                                                                                    steerPrompt(state, s, turn, text, card) {
                                                                                        state.logged &&
                                                                                            state.authGeneration == uiAuth &&
                                                                                            canChat(s.botProfile) &&
                                                                                            !isSessionDenied(s)
                                                                                    }
                                                                                },
                                                                            ) { message ->
                                                                                startNative(
                                                                                    s,
                                                                                    message,
                                                                                    Api.newIdempotencyKey(),
                                                                                    attachments = emptyList(),
                                                                                    consumeDraft = false,
                                                                                )
                                                                            }
                                                                        },
                                                                        visit = { s ->
                                                                            val snapshot = localSnapshot(s)
                                                                            switchTo(s.key)
                                                                            revealDestinationChat()
                                                                            if (state.current === s) resultAccess.reads.entering(s, snapshot)
                                                                        },
                                                                    )
                                                                },
                                                            actions = structuredActions,
                                                            target = ::currentChatItem,
                                                            organization = organization,
                                                            mutations = sidebarMutations,
                                                            forkChildKeys = archivedForkChildKeys,
                                                        ) { tools, dismiss ->
                                                            SessionToolsSheet(
                                                                title = visibleChatTitle,
                                                                settings = displaySettings,
                                                                actions = tools,
                                                                onDismiss = dismiss,
                                                                parameterState = activeParamState,
                                                                onOpenModelParameters = openModelParameters,
                                                                contextSummary = activeContextSummary,
                                                                onOpenContextUsage = openContextUsage,
                                                            ) {
                                                                val roomReview = resultAccess.roomResultReview()
                                                                if (roomReview != null) {
                                                                    RoomResultTool(roomReview, resultAccess.resultEntries) { result ->
                                                                        if (resultInbox.currentResult(result, resultAccess.resultEpoch)) {
                                                                            dismiss()
                                                                            resultCoordinator.showResultDetails(result)
                                                                        }
                                                                    }
                                                                }
                                                                ConversationTools(
                                                                    profile =
                                                                        activeChatProfile?.takeIf {
                                                                            val verified =
                                                                                if (currentRoom == null) {
                                                                                    showVerifiedHistory
                                                                                } else {
                                                                                    showSessionHistory
                                                                                }
                                                                            verified && canDisplayProfile(it)
                                                                        },
                                                                    review = resultAccess.privateChatReview(),
                                                                    editable = canEditTarget(session),
                                                                    canUseQueue = currentRoom == null && canEditTarget(session),
                                                                    openOverlay = { target ->
                                                                        dismiss()
                                                                        if (state.logged &&
                                                                            state.authGeneration == uiAuth &&
                                                                            state.current === session
                                                                        ) {
                                                                            parity.openChatOverlay(target)
                                                                        }
                                                                    },
                                                                    openPage = { target ->
                                                                        dismiss()
                                                                        if (state.logged &&
                                                                            state.authGeneration == uiAuth &&
                                                                            state.current === session
                                                                        ) {
                                                                            parity.openRoute(target)
                                                                        }
                                                                    },
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            },
                                            compactHeight = splitCompactHeight,
                                        )
                                    }
                                    val chatBtwCount = if (isPrivateAuthority) sprint.btwExchanges[session.key]?.size ?: 0 else 0
                                    val chatBgCount = if (isPrivateAuthority) wave2.backgroundTasksBySession[session.key]?.size ?: 0 else 0
                                    var seenBtwCount by remember(session.key) { mutableIntStateOf(chatBtwCount) }
                                    var seenBgCount by remember(session.key) { mutableIntStateOf(chatBgCount) }
                                    LaunchedEffect(session.key, chatBtwCount, chatBgCount) {
                                        val added = chatBtwCount > seenBtwCount || chatBgCount > seenBgCount
                                        seenBtwCount = chatBtwCount
                                        seenBgCount = chatBgCount
                                        if (added) sidePanel?.showTasks()
                                    }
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
                                                    startNative(
                                                        target,
                                                        head.text,
                                                        head.id,
                                                        fromQueue = true,
                                                        attachments = head.attachments,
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
                                                        RecheckConversations(session)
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
                                                        item.source.result?.let(resultCoordinator::showResultDetails) ?: resultCoordinator.reviewTask(item)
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
                                                val reviewedTask = taskAccess.locate(session)
                                                val commandRoute = taskAccess.routeEpoch
                                                val pendingRewrite = if (isPrivateAuthority) sprint.pendingRecoveryFor(session) else null

                                                fun stillPendingRewrite(): Boolean {
                                                    val current =
                                                        pendingRewrite != null &&
                                                            state.current === session &&
                                                            state.logged &&
                                                            state.authGeneration == uiAuth &&
                                                            canEditTarget(session) &&
                                                            taskAccess.routeEpoch == commandRoute &&
                                                            canChat(session.botProfile) &&
                                                            sprint.pendingRecoveryFor(session) == pendingRewrite
                                                    if (!current && state.current === session && canEditTarget(session)) {
                                                        session.queueNotice = "恢复记录或连接已变化。请重新核对。"
                                                    }
                                                    return current
                                                }
                                                val interjectionIssue =
                                                    if (session.live?.finished == false) {
                                                        taskAccess.interjectionIssue(reviewedTask, session, commandRoute)
                                                    } else {
                                                        "请在任务执行时插话。"
                                                    }
                                                val chatSlashCaps =
                                                    if (currentRoom == null && showVerifiedHistory) {
                                                        buildSlashCommandCapabilities(
                                                            isPrivateSession = true,
                                                            isReadOnly = session.directoryViewOnly,
                                                            isSessionAuthority = isPrivateAuthority,
                                                            hasSessionId = session.sessionId != null,
                                                            isStreaming = session.live?.finished == false,
                                                            params = sessionChoices?.state ?: activeParamState,
                                                            routeIssue = privateIssue,
                                                            contextAvailable = openContextUsage != null,
                                                            contextIssue = activeParamState?.contextIssue,
                                                            hasRewindableUserMessage =
                                                                authoritativeHistoryCurrent &&
                                                                    findLastRewindableUserMessage(session.messages) != null,
                                                            canBackground = true,
                                                            canMoa = true,
                                                            supportedWorkflowCommands = WAVE2_SAFE_WORKFLOW_DISPATCH_NAMES,
                                                            canLoadHandoff = handoffProfile != null,
                                                        ).copy(
                                                            canRetryInFlight =
                                                                session.live?.finished == false &&
                                                                    session.live?.native?.recoveryAction != null,
                                                            canDiscardWaiting =
                                                                session.queue.clearableCount > 0 && session.queue.steering == null,
                                                            canReviewAttachments =
                                                                SLASH_MEDIA_CAPABILITY in activeChatRuntimeSummary?.capabilities.orEmpty(),
                                                            canSteerRunning = interjectionIssue == null,
                                                            steerIssue = interjectionIssue,
                                                        )
                                                    } else {
                                                        null
                                                    }
                                                DisposableEffect(parity, session, chatSlashCaps) {
                                                    parity.chatCommands = chatSlashCaps
                                                    onDispose { if (parity.chatCommands === chatSlashCaps) parity.chatCommands = null }
                                                }
                                                val retainsReplyTarget = {
                                                    taskAccess.actionable(reviewedTask) === session && state.authGeneration == uiAuth
                                                }
                                                val replyVisible =
                                                    rememberPromptPresentation(session) {
                                                        state.current === session && navigation.page == HomePage.Chat && mayReadNow()
                                                    }
                                                val mayReply = { retainsReplyTarget() && replyVisible() }
                                                val chooseCommandStop: (String) -> Unit = { stopCommandInput ->
                                                    if (mayReply() &&
                                                        session.input == stopCommandInput &&
                                                        session.live?.let(session::canRequestStop) == true
                                                    ) {
                                                        if (extractSlashOverlayQuery(stopCommandInput.trim()) != null) session.input = ""
                                                        parity.chooseStop(session, reviewedTask)
                                                    } else if (state.current === session && taskAccess.resolve(reviewedTask) === session) {
                                                        session.queueNotice = "任务或输入已变化。请重新选择。"
                                                    }
                                                }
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
                                                                if (sidePanel != null) {
                                                                    if (sidePanel.showTasks()) subagentRequest = request
                                                                } else if (wave2.splitState.activePane != null) {
                                                                    wave2.selectSplitPane(SplitSecondaryPane.SUBAGENT, availableSplitPanes)
                                                                    subagentRequest = request
                                                                }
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
                                                                observeDirectorySession(session)
                                                            },
                                                            scope = scope,
                                                        )
                                                    val routeRefreshInFlight =
                                                        remember(session, session.live, api, state.authGeneration) {
                                                            java.util.concurrent.atomic
                                                                .AtomicBoolean(false)
                                                        }
                                                    val unavailableRouteRefresh: (() -> Unit)? =
                                                        session.botProfile
                                                            ?.takeIf {
                                                                it in profiles.chatUnavailable &&
                                                                    state.logged &&
                                                                    !isSessionDenied(session) &&
                                                                    !session.directoryViewOnly
                                                            }?.let { profile ->
                                                                val auth = state.authGeneration
                                                                val gateway = api.nativeGateway.withProfile(profile)
                                                                val gatewayAuth = gateway.authenticationGeneration
                                                                val ownerAccount = api.taskAccountKey()
                                                                val grant = profiles.avatarGrant(profile)
                                                                val epoch = sprint.captureSessionEpoch(session.key)
                                                                val capturedTurn = session.live
                                                                val capturedNative = capturedTurn?.native
                                                                val capturedAction = capturedNative?.recoveryAction
                                                                if (grant != null &&
                                                                    capturedTurn != null &&
                                                                    capturedNative != null &&
                                                                    capturedAction != null
                                                                ) {
                                                                    val sameTurn = {
                                                                        val idx = directoryRouter.identityIndex()
                                                                        val curAuth =
                                                                            api.nativeGateway
                                                                                .withProfile(profile)
                                                                                .authenticationGeneration
                                                                        state.logged &&
                                                                            state.authGeneration == auth &&
                                                                            curAuth == gatewayAuth &&
                                                                            api.taskAccountKey() == ownerAccount &&
                                                                            state.sessions[session.key] === session &&
                                                                            session.live === capturedTurn &&
                                                                            !capturedTurn.finished &&
                                                                            session.botProfile == profile &&
                                                                            canDisplayProfile(profile) &&
                                                                            !isSessionDenied(session) &&
                                                                            !idx.crossesForkBoundary(session) &&
                                                                            sprint.isSessionEpochCurrent(
                                                                                session.key,
                                                                                epoch,
                                                                            ) &&
                                                                            !session.directoryViewOnly
                                                                    }
                                                                    buildUnavailableRouteRefreshAction(
                                                                        profile = profile,
                                                                        native = capturedNative,
                                                                        recoveryAction = capturedAction,
                                                                        inFlight = routeRefreshInFlight,
                                                                        scope = scope,
                                                                        stillOwns = {
                                                                            sameTurn() &&
                                                                                profiles.avatarGrant(profile) == grant
                                                                        },
                                                                        isPermissionDeniedSince = {
                                                                            sameTurn() &&
                                                                                profiles.wasPermissionDeniedSince(
                                                                                    profile,
                                                                                    grant,
                                                                                )
                                                                        },
                                                                        refreshProfile = { profiles.reload(it) },
                                                                        clearUnavailable = { profiles.retryChat(it) },
                                                                        onInspect = {
                                                                            val loc = taskAccess.locate(session)
                                                                            val pendingRisk =
                                                                                session.observedNative != null ||
                                                                                    session.nativePending
                                                                                        ?.hasSubmissionRisk == true
                                                                            taskAccess.actionable(loc) === session &&
                                                                                pendingRisk &&
                                                                                retryLast(
                                                                                    session,
                                                                                    confirmReplay = false,
                                                                                )
                                                                        },
                                                                        onUnauthorized = { handle401(auth) },
                                                                        formatError = { botProfileFeedback(it) },
                                                                    )
                                                                } else {
                                                                    null
                                                                }
                                                            }
                                                    ChatScreen(
                                                        p = p,
                                                        recoveryActions =
                                                            if (recovery == null || currentRoom != null) {
                                                                null
                                                            } else {
                                                                { focus ->
                                                                    val modelCommands = parity.sessionModelCommands
                                                                    ErrorRecoveryHost(
                                                                        controller = parity.errorRecoveryController,
                                                                        ticket = recovery,
                                                                        access = taskAccess,
                                                                        stillVisible = {
                                                                            state.current === session &&
                                                                                navigation.page == HomePage.Chat &&
                                                                                workspace == null &&
                                                                                parity.errorRecoveryController.recoveries.ticket(
                                                                                    session,
                                                                                    taskAccess,
                                                                                ) ===
                                                                                recovery
                                                                        },
                                                                        onRetryInPlace = {
                                                                            when (recovery.kind) {
                                                                                RecoveryKind.History ->
                                                                                    coldStartRestore.retryHistory(session)
                                                                                RecoveryKind.Submission -> retryLast(session)
                                                                                RecoveryKind.Terminal -> Unit
                                                                            }
                                                                        },
                                                                        onRestoreDraft = {
                                                                            if (session.queue.entries.isNotEmpty()) {
                                                                                parity.openChatOverlay(ParityChatOverlay.QueueAndStop)
                                                                            } else if (session.live == null && canEditTarget(session)) {
                                                                                focus()
                                                                            } else {
                                                                                session.queueNotice = "原消息保留在对话中。停止当前轮可取回未发送的原稿。"
                                                                            }
                                                                        },
                                                                        onInspectPartialResults = {
                                                                            coldStartRestore.retryHistory(session)
                                                                        },
                                                                        onCompactContext = {
                                                                            val profile = recovery.target.owner.profile
                                                                            if (compactActiveSession != null &&
                                                                                canChat(profile) &&
                                                                                session.live == null &&
                                                                                session.controlsAvailable(profile) &&
                                                                                sprint.compactingSessionKey == null &&
                                                                                activeParamState?.applying != true
                                                                            ) {
                                                                                if (taskAccess.resolve(recovery.target) === session &&
                                                                                    session.botProfile == profile
                                                                                ) {
                                                                                    reviewSessionControl(SlashCommandId.Compact, null)
                                                                                } else {
                                                                                    session.queueNotice = "任务已变化。请核对会话。"
                                                                                }
                                                                            } else {
                                                                                session.queueNotice = "当前无法压缩。请刷新会话记录，或新建对话。"
                                                                            }
                                                                        },
                                                                        onOpenRoute = { route ->
                                                                            parity.openForBot(route, recovery.target.owner)
                                                                        },
                                                                        onSessionModel = {
                                                                            if (modelCommands == null ||
                                                                                parity.sessionModelCommands !== modelCommands ||
                                                                                state.current !== session ||
                                                                                taskAccess.resolve(recovery.target) !== session
                                                                            ) {
                                                                                "对话或权限已变。请重新选择模型。"
                                                                            } else {
                                                                                modelCommands.execute(
                                                                                    CommandPaletteScope(modelOwner = modelCommands.owner),
                                                                                    null,
                                                                                )
                                                                            }
                                                                        },
                                                                        onReconnectServer = {
                                                                            coldStartRestore.retryHistory(session)
                                                                            directoryPolling.changed(recovery.target.owner.profile)
                                                                        },
                                                                        onSwitchServer = onSwitchServer,
                                                                        onNewChat = {
                                                                            openBotDraft(
                                                                                recovery.target.owner.profile,
                                                                                recovery.target.owner.login,
                                                                            )
                                                                        },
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
                                                                canPrepareInquiry(request, uiAuth) &&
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
                                                                                        startNative(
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
                                                        onStop = { stop(session, it) },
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
                                                        onSendDroppedPhoto = ::sendDroppedPhoto,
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
                                                                            observeDirectorySession(session)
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
                                                        onBranch = ::startFork,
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
                                                        cachedMatch =
                                                            if (session.previewUnavailable) {
                                                                null
                                                            } else {
                                                                cachedLocation
                                                                    ?.takeIf { loc ->
                                                                        val expectedQualified =
                                                                            session.historySessionId?.let {
                                                                                profileSessionKey(
                                                                                    session.botProfile,
                                                                                    it,
                                                                                )
                                                                            }
                                                                        loc.sessionKey == session.key &&
                                                                            loc.storedId == session.historySessionId &&
                                                                            (
                                                                                loc.qualifiedSessionKey.isBlank() ||
                                                                                    loc.qualifiedSessionKey == expectedQualified
                                                                            ) &&
                                                                            (
                                                                                loc.qualifiedSessionKey.isBlank() ||
                                                                                    loc.invalidationEpoch ==
                                                                                    currentSearchInvalidationEpoch(loc.qualifiedSessionKey)
                                                                            )
                                                                    }?.message
                                                            },
                                                        sourceToReveal = inboxState.requestedLocation?.takeIf { it.sessionKey == session.key },
                                                        promptToReveal = inboxState.requestedPrompt?.takeIf { it.sessionKey == session.key },
                                                        onPromptRevealed = { inboxState.clearPrompt() },
                                                        onRevealGroupEvent = { eventId ->
                                                            currentRoom?.let { inboxState.requestGroupEvent(GroupEventLocation(it.key, eventId)) }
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
                                                                        observeDirectorySession(session)
                                                                        return@reviewedPromptTakeover
                                                                    }
                                                                    val route = taskAccess.routeEpoch
                                                                    val target = taskAccess.locate(session)
                                                                    val checkpoint = session.nativePending
                                                                    connectNative(session, turn, retrySubmission = false, allowTakeover = {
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
                                                                    inspectInterrupted(session, turn, manual = true)
                                                                } else {
                                                                    coldStartRestore.retryHistory(session)
                                                                }
                                                            }
                                                        },
                                                        onTogglePart = { row, index -> toggleTimelinePart(session, row, index) },
                                                        onSettled = { commitTurn(session, it) },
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
                                                                                        GroupEventLocation(source.key, eventId))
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
                                                        onEditResend =
                                                            if (authoritativeHistoryCurrent) {
                                                                { targetMsg, newText, finishEdit ->
                                                                    sprint.editResend(
                                                                        retainSelection = {
                                                                            state.current === session &&
                                                                                canChat(
                                                                                    activeChatProfile,
                                                                                )
                                                                        },
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        targetMsg = targetMsg,
                                                                        newText = newText,
                                                                        finishEdit = finishEdit,
                                                                        authGen = uiAuth,
                                                                        onRewindConfirmed = { targetId, newHeadId ->
                                                                            applyLocalRewind(session, targetId, newHeadId)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(
                                                                                session,
                                                                                force = true,
                                                                            )
                                                                        },
                                                                        supportsReply = {
                                                                            uiAuth == state.authGeneration &&
                                                                                state.logged &&
                                                                                chatContracts[activeChatProfile] ==
                                                                                NativeChatContract.SessionAuthority &&
                                                                                wave2.hermesFeatures(api).structuredReply
                                                                        },
                                                                        onSubmitRewound = { subId, draft, submitFiles, reply ->
                                                                            submitRewoundTurn(session, subId, draft, submitFiles, reply)
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                        expectedHistoryFingerprint = currentHistoryFingerprint,
                                                                        resolveAttachments = { verified ->
                                                                            sprint.resolveRewindAttachments(
                                                                                session.key,
                                                                                verified,
                                                                                attachmentStore,
                                                                            )
                                                                        },
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onUndoLastTurn =
                                                            if (authoritativeHistoryCurrent) {
                                                                {
                                                                    sprint.undoLastTurn(
                                                                        retainSelection = {
                                                                            state.current === session &&
                                                                                canChat(
                                                                                    activeChatProfile,
                                                                                )
                                                                        },
                                                                        store = state.drafts,
                                                                        resolveAttachments = { verified ->
                                                                            sprint.resolveRewindAttachments(
                                                                                session.key,
                                                                                verified,
                                                                                attachmentStore,
                                                                            )
                                                                        },
                                                                        supportsReply = {
                                                                            uiAuth == state.authGeneration &&
                                                                                state.logged &&
                                                                                chatContracts[activeChatProfile] ==
                                                                                NativeChatContract.SessionAuthority &&
                                                                                wave2.hermesFeatures(api).structuredReply
                                                                        },
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        authGen = uiAuth,
                                                                        onRewindConfirmed = { targetId, newHeadId ->
                                                                            applyLocalRewind(session, targetId, newHeadId)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(
                                                                                session,
                                                                                force = true,
                                                                            )
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                        expectedHistoryFingerprint = currentHistoryFingerprint,
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        canRegenerateLast =
                                                            authoritativeHistoryCurrent &&
                                                                session.live?.finished != false &&
                                                                findLastRewindableUserMessage(session.messages) != null,
                                                        regenerateBusy = sprint.regeneratingSessionKey == session.key,
                                                        onRegenerateLast =
                                                            if (authoritativeHistoryCurrent) {
                                                                { assistantMsg ->
                                                                    sprint.regenerateLast(
                                                                        retainSelection = {
                                                                            state.current === session &&
                                                                                canChat(
                                                                                    activeChatProfile,
                                                                                )
                                                                        },
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        assistantMsg = assistantMsg,
                                                                        authGen = uiAuth,
                                                                        onRewindConfirmed = { targetId, newHeadId ->
                                                                            applyLocalRewind(session, targetId, newHeadId)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(
                                                                                session,
                                                                                force = true,
                                                                            )
                                                                        },
                                                                        supportsReply = {
                                                                            uiAuth == state.authGeneration &&
                                                                                state.logged &&
                                                                                chatContracts[activeChatProfile] ==
                                                                                NativeChatContract.SessionAuthority &&
                                                                                wave2.hermesFeatures(api).structuredReply
                                                                        },
                                                                        onSubmitRewound = { subId, draft, submitFiles, reply ->
                                                                            submitRewoundTurn(session, subId, draft, submitFiles, reply)
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                        resolveAttachments = { targetMsg ->
                                                                            sprint.resolveRewindAttachments(
                                                                                session.key,
                                                                                targetMsg,
                                                                                attachmentStore,
                                                                            )
                                                                        },
                                                                        expectedHistoryFingerprint = currentHistoryFingerprint,
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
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
                                                                        renaming =
                                                                            ChatTitleRequest.open(
                                                                                request,
                                                                                currentChatItem(),
                                                                                sidebarMutations,
                                                                            ) {
                                                                                !minimal &&
                                                                                    chatOwnsKeyboard() &&
                                                                                    canEditTarget(session) &&
                                                                                    !attachmentIntake.isImporting(session) &&
                                                                                    taskAccess.actionable(reviewedTask) === session
                                                                            }
                                                                        if (renaming == null) {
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
                                                        onRestorePendingRewind =
                                                            if (isPrivateAuthority && session.sessionId != null) {
                                                                resume@{
                                                                    if (!stillPendingRewrite()) return@resume
                                                                    sprint.restorePendingRecovery(
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        authGen = uiAuth,
                                                                        retained = {
                                                                            state.current === session &&
                                                                                state.logged &&
                                                                                uiAuth == state.authGeneration &&
                                                                                canEditTarget(session) &&
                                                                                commandRoute == taskAccess.routeEpoch &&
                                                                                canChat(session.botProfile)
                                                                        },
                                                                        onRewindConfirmed = { targetId, newHeadId ->
                                                                            applyLocalRewind(session, targetId, newHeadId)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(
                                                                                session,
                                                                                force = true,
                                                                            )
                                                                        },
                                                                        supportsReply = {
                                                                            uiAuth == state.authGeneration &&
                                                                                state.logged &&
                                                                                chatContracts[activeChatProfile] ==
                                                                                NativeChatContract.SessionAuthority &&
                                                                                wave2.hermesFeatures(api).structuredReply
                                                                        },
                                                                        onSubmitRewound = { subId, draft, submitFiles, reply ->
                                                                            submitRewoundTurn(session, subId, draft, submitFiles, reply)
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                        resolveAttachmentsByIds = { savedIds ->
                                                                            sprint.resolveRewindAttachmentsByIds(
                                                                                session,
                                                                                savedIds,
                                                                                attachmentStore,
                                                                            )
                                                                        },
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onCheckPendingRewindProgress =
                                                            if (isPrivateAuthority && session.sessionId != null) {
                                                                resume@{
                                                                    if (!stillPendingRewrite()) return@resume
                                                                    sprint.checkPendingRecoveryProgress(
                                                                        session = session,
                                                                        profile = activeChatProfile,
                                                                        authGen = uiAuth,
                                                                        retained = {
                                                                            state.current === session &&
                                                                                state.logged &&
                                                                                uiAuth == state.authGeneration &&
                                                                                canEditTarget(session) &&
                                                                                commandRoute == taskAccess.routeEpoch &&
                                                                                canChat(session.botProfile)
                                                                        },
                                                                        onReloadHistory = {
                                                                            historyLoader.requestSessionHistory(
                                                                                session,
                                                                                force = true,
                                                                            )
                                                                        },
                                                                        onHint = { session.feedback.report(SessionIssue.Rewrite, it) },
                                                                        onUnauthorized = ::handle401,
                                                                    )
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onBringBackPendingRewindDraft =
                                                            if (isPrivateAuthority) {
                                                                { approved ->
                                                                    stillPendingRewrite() &&
                                                                        sprint.bringBackPendingRecoveryDraft(
                                                                            session,
                                                                            attachmentStore,
                                                                            approved,
                                                                        ) { session.queueNotice = it }
                                                                }
                                                            } else {
                                                                null
                                                            },
                                                        onDismissPendingRewind = {
                                                            if (stillPendingRewrite()) {
                                                                sprint.dismissPendingRecovery(
                                                                    session,
                                                                )
                                                            }
                                                        },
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
                                                                        startNative(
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
                                                                showForkComparison()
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
                                                        onBranchWithDraft = if (authoritativeHistoryCurrent) ::startFork else null,
                                                        statusBarConfig = parity.activeChatStatusBarConfig,
                                                        liveMetrics = activeChatLiveMetrics,
                                                        onOpenAnalytics = { parity.openRoute(ParityRoute.Analytics) },
                                                        compactingContext = sprint.compactingSessionKey == session.key,
                                                    )
                                                }
                                            }
                                            if (activeChatProfile != null &&
                                                sessionChoices?.confirmation != null &&
                                                parameterMenu == SessionMenu.Models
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
                                                        parameterMenu = null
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
                                                    if (navigation.page != HomePage.Search) {
                                                        historySearchOrigin = navigation.captureOrigin(state.current)
                                                    }
                                                    requestedHistorySearch = HistorySearchRequest(query, sessionQuery)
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

        RootGroupAndWorkgroupOverlayHost(
            groupState = groupWorkgroup,
            stores =
                GroupOverlayStores(
                    api = api,
                    appState = state,
                    profiles = profiles,
                    groups = groups,
                    groupPeers = groupPeers,
                    workgroupStore = workgroupStore,
                    workspaces = workspaces,
                    taskAccess = taskAccess,
                    attachmentStore = attachmentStore,
                    chatContracts = chatContracts,
                ),
            meetingController = meetingController,
            context =
                GroupOverlayContext(
                    palette = p,
                    minimal = minimal,
                    session = session,
                    currentRoomSlot = currentRoomSlot,
                    currentRoom = currentRoom,
                    primaryBot = primaryBot,
                    memberApprovalState = memberApprovalState,
                    approvalActive = approvalActive,
                    detachedSearchMatch = detachedSearchMatch,
                ),
            actions =
                GroupOverlayActions(
                    canDisplayProfile = ::canDisplayProfile,
                    canEditTarget = ::canEditTarget,
                    roomSlot = ::roomSlot,
                    isSessionDenied = ::isSessionDenied,
                    startReviewNative = { reviewer, question, key, files, delivery, onOutcome ->
                        startNative(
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
                    openMemberApproval = ::openMemberApproval,
                    revealDestinationChat = ::revealDestinationChat,
                    onNewChat = ::newChat,
                    onUnauthorized = ::handle401,
                    currentSearchInvalidationEpoch = ::currentSearchInvalidationEpoch,
                    onDismissDetachedSearchMatch = { detachedSearchMatch = null },
                ),
        )
        val workspaceCore =
            RootWorkspaceCore(
                api = api,
                state = state,
                accountKey = accountKey,
                navigation = navigation,
                sessionNavigation = sessionNavigation,
                scheduleNavigation = scheduleNavigation,
                taskAccess = taskAccess,
                profiles = profiles,
                sprint = sprint,
                wave2 = wave2,
                groups = groups,
                parity = parity,
            )
        val workspaceStores =
            RootWorkspaceStores(
                workspaces = workspaces,
                accountLibrary = accountLibrary,
                libraryActions = libraryActions,
                localSearch = localSearch,
                botPreferences = botPreferences,
                persistence = persistence,
                directoryPolling = directoryPolling,
                directoryRouter = directoryRouter,
                attachmentStore = attachmentStore,
                attachmentIntake = attachmentIntake,
            )
        val sessionPolicies =
            RootSessionPolicies(
                canDisplayProfile = ::canDisplayProfile,
                canListSessions = ::canListSessions,
                canEditTarget = ::canEditTarget,
                isSessionDenied = ::isSessionDenied,
                roomSlot = ::roomSlot,
                privateDraftRecipient = resultCoordinator::privateDraftRecipient,
                localSnapshot = ::localSnapshot,
                nextRoute = ::nextRoute,
                setNextProfile = { nextProfile = it },
                revealDestinationChat = ::revealDestinationChat,
            )
        if (state.logged) {
            RootWorkspaceLayerHost(
                core = workspaceCore,
                stores = workspaceStores,
                policies = sessionPolicies,
                locals =
                    RootWorkspaceLocals(
                        forkChildKeys = currentForkChildKeys(forkLinks),
                        agentDistributionClient = agentDistributionClient,
                        botProfileClient = botProfileClient,
                        subagentControlClient = subagentControlClient,
                        agentActions = resultCoordinator.agentActions,
                        approvalJobSelections = approvalJobSelections,
                    ),
                settings =
                    RootSettingsScope(
                        servers =
                            RootSettingsServerHost(
                                dashboard = activity.dashboard,
                                dashboardAccount = dashboardAccount,
                                loginTabs = activity.loginTabs,
                                savedLogins = savedLogins,
                                serverNotice = serverNotice,
                                onServerNotice = { serverNotice = it },
                                connectionStatus = connectionStatus,
                                onSelectSavedServer = ::selectSavedServer,
                                onLeaveWorkspace = ::leaveWorkspace,
                                onSwitchServer = onSwitchServer,
                                onClaimLegacy = onClaimLegacy,
                                onSignOut = ::endSession,
                            ),
                        capabilities =
                            RootSettingsCapabilities(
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
                            ),
                        displaySettings = displaySettings,
                        themePreferences = activity.themePreferences,
                        settingsHomeScroll = settingsHomeScroll,
                        primaryBot = primaryBot,
                        accountInfo = accountInfo,
                        minimal = minimal,
                        usageMode = usageMode,
                        onChangeMode = { changeMode(it) },
                    ),
                schedule =
                    RootScheduleScope(
                        verifiedRoutes = verifiedRoutes,
                        scheduledDrafts = scheduledDrafts,
                        planSubmitter = planSubmitter,
                        branchPrefs = ::branchPrefs,
                        openScheduledInquiry = ::openScheduledInquiry,
                        onUnauthorized = ::handle401,
                    ),
                homeState = homeState,
                directoryContent = directoryContent,
            )
        }
        RootTransferDestinationOverlay(
            core = workspaceCore,
            stores = workspaceStores,
            policies = sessionPolicies,
            transfer =
                RootTransferScope(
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
                ),
            minimal = minimal,
        )
        val paletteRouter =
            RootPaletteRecordRouter(
                core = workspaceCore,
                stores = workspaceStores,
                policies = sessionPolicies,
                palette =
                    RootPaletteCallbacks(
                        minimal = minimal,
                        paletteCatalog = { paletteCatalog },
                        onRequestedProject = { requestedProject = it },
                        onPaletteConversation = { paletteConversation = it },
                    ),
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
                    if (navigation.page != HomePage.Search) historySearchOrigin = navigation.captureOrigin(state.current)
                    requestedHistorySearch = HistorySearchRequest(query, sessionQuery)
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
            onExecuteBranchFromMessage = ::startFork,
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
                        request.dispatch(state, taskAccess, sprint, ::commitTurn) { target, item, selected, onResult ->
                            startNative(
                                target,
                                item.text,
                                item.id,
                                fromQueue = true,
                                attachments = item.attachments,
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
                connectNative(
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
        activity.pendingParityAction?.let { delivery ->
            InboundReviewHost(
                delivery = delivery,
                account = { activity.dashboard.account },
                state = state,
                profiles = profiles,
                access = taskAccess,
                recipient = resultCoordinator::privateDraftRecipient,
                claim = { activity.consumeInbound(delivery) },
                onPermissions = { parity.openRoute(ParityRoute.MobileGrants) },
                notify = { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() },
                onOpen = open@{ review ->
                    val owner = review.owner
                    val profile = owner.profile
                    if (!taskAccess.retains(owner) ||
                        !scheduleNavigation.canLeaveWorkspace() ||
                        !scheduleNavigation.canLeavePane()
                    ) {
                        return@open false
                    }
                    when (val link = delivery.link) {
                        is HermesDeepLink.PluginInstall ->
                            parity.openForBot(ParityRoute.Plugins, owner, RouteFocus.InstallPlugin(link))
                        is HermesDeepLink.SkillInstall ->
                            parity.openForBot(ParityRoute.Plugins, owner, RouteFocus.InstallSkill(link))
                        is HermesDeepLink.ConnectionsDone ->
                            parity.openForBot(ParityRoute.HostedConnectors, owner)
                        is HermesDeepLink.BlueprintInstantiate -> {
                            navigation.showDetail(
                                HermesWorkspace.Schedule(
                                    sourceProfile = profile,
                                    blueprint = link.blueprintName,
                                    requestedOwner = owner,
                                ),
                            )
                            true
                        }
                        is HermesDeepLink.Unsupported -> false
                        is HermesDeepLink.Launch, null -> {
                            val prompt = delivery.prompt
                            val sid = delivery.sessionId
                            val requested = review.session
                            when {
                                sid != null && requested != null -> {
                                    val local = requested.local?.let { taskAccess.resolve(it) }
                                    if (!openWorkspaceSession(sid, profile = profile, draft = prompt) { target, row ->
                                            row == requested.directory &&
                                                target.botProfile == profile &&
                                                !target.stale &&
                                                !isSessionDenied(target) &&
                                                (requested.local == null || local === target) &&
                                                taskAccess.retains(owner, sid) &&
                                                (
                                                    prompt == null ||
                                                        canEditTarget(target) &&
                                                        target.hostedRoomKey == null &&
                                                        !target.workflow.writing &&
                                                        !target.replacement.writing &&
                                                        target.sideImageDispatch == null &&
                                                        target.queue.steering?.keptDraft != true
                                                )
                                        }
                                    ) {
                                        return@open false
                                    }
                                }
                                prompt != null -> {
                                    val recipient = review.draft ?: return@open false
                                    if (!placePrivateDraft(recipient, prompt, emptyList())) return@open false
                                }
                                review.origin != null -> {
                                    if (taskAccess.resolve(review.origin) !== state.current) return@open false
                                    revealDestinationChat()
                                }
                                delivery.mode == HermesLaunchTargetMode.NEW_CHAT ||
                                    delivery.mode == HermesLaunchTargetMode.CHAT -> {
                                    if (!canChat(profile)) return@open false
                                    openBotDraft(profile, owner.login)
                                    if (state.current !== state.composer || state.current.botProfile != profile) return@open false
                                }
                            }
                            when (delivery.mode) {
                                HermesLaunchTargetMode.FILES -> parity.openForBot(ParityRoute.WorkspaceFiles(), owner)
                                HermesLaunchTargetMode.COMMAND_CENTER -> parity.openForBot(ParityRoute.CommandCenter, owner)
                                HermesLaunchTargetMode.VOICE -> parity.openForBot(ParityRoute.LiveVoice, owner)
                                else -> true
                            }
                        }
                    }
                },
            )
        }
    }
}
