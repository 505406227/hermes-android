package app.hermes.android

import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWindowAppearance
import app.hermes.android.designsystem.resolveHermesWindowAppearance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    val access =
        rememberRootSessionAccessPolicy(
            state = state,
            profiles = profiles,
            botPreferences = botPreferences,
            groups = groups,
            readingPositions = readingPositions,
            inputHistories = inputHistories,
        )

    val sprint =
        remember(api, accountKey, chatContracts, profiles, state.logged, state.authGeneration) {
            SprintWorkspaceController(
                context = ctx.applicationContext,
                api = api,
                accountKey = accountKey,
                scope = scope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = access::canDisplayProfile,
                sessionAliases = access::sessionAliases,
                chatDraftPrefs = prefs,
                modelProfilePreferences = botPreferences,
                modelProfiles = profiles,
                revokeDiscoveries = { profile, sid -> parity.artifactTracker.revoke(api.origin.toString(), profile, sid) },
                onContractObserved = { profile, contract -> chatContracts[profile] = contract },
            )
        }

    val organization =
        remember(api, accountKey, state, sprint) {
            SessionOrganization(ctx.accountPreferences("shelves", accountKey)) { access.currentForkChildKeys() }
        }
    val personalAccess =
        remember(api, accountKey, organization, templates) {
            PersonalSessionAccess(
                ctx.accountPreferences("personalAccess", accountKey),
                savedSessions = { readSavedSessionIndex(prefs).entries },
            ) { personalSessionSources(organization, templates, recoverAliases = true, parents = access.currentForkParentMap()) }
        }
    val archives = remember(organization, state.authGeneration) { ArchiveChanges() }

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
                isProfileAllowed = access::canDisplayProfile,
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
    access.bindDirectoryOwners(sprint, personalAccess, taskAccess)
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
            createGuardedSubagentControlClient(api, state, profiles, sprint, taskAccess)
        }
    val searchState =
        rememberRootSearchNavigationState(
            state = state,
            navigation = navigation,
            localSearch = localSearch,
        )
    val accountLibrary =
        remember(wave2, groups) {
            val generation = state.authGeneration
            AccountLibrary(
                wave2,
                groups,
                { state.logged && state.authGeneration == generation },
                access::canDisplayProfile,
                { profile, id -> sprint.isDirectoryDenied(profile) || taskAccess.sessionHidden(profile, id) },
                access::sessionAliases,
                api.sentPhotos(),
            )
        }
    BindAccountLibraryEffects(accountLibrary, groups, templates)
    val multiSelectDeleteMode = navigation.settingsOrigin?.selecting == true
    ListeningSession(accountKey, state.logged, profiles, groups, workspaces)
    val groupWorkgroup =
        rememberGroupAndWorkgroupState(
            profiles = profiles,
            taskAccess = taskAccess,
            authGeneration = state.authGeneration,
        )
    val directoryFilters = rememberSessionDirectoryFilterState(state.authGeneration)
    val groupRoomRefresh = rememberRootGroupRoomRefreshCoordinator(groups, state.authGeneration)
    val connectionState = rememberRootConnectionStatusState(api, state, workspaces)
    val capabilityReads = remember(api, state.logged, state.authGeneration) { CapabilityReads(scope) }
    val capabilitySnapshots = capabilityReads.values
    val primaryBot = botDirectory?.defaultProfile
    val network = rememberDeviceNetwork(ctx, activity.lifecycle)
    val networkRoute = resolveRootNetworkRoute(api, network, state.logged)
    val instanceUsesRoute = networkRoute.instanceUsesRoute
    val networkOnline = networkRoute.networkOnline
    val networkRestricted = networkRoute.networkRestricted
    val networkRevision = networkRoute.networkRevision
    val chatConnections by api.nativeGateway.activeChatConnections.collectAsState()

    fun branchPrefs(profile: String?) = branchPrefsFor(ctx, prefs, accountKey, profile)
    val routes = access.routes
    val verifiedRoutes = access.verifiedRoutes
    val forkLinks = rememberRootForkLinks(ctx, prefs, accountKey, state, routes)
    var workspace by navigation::workspace
    val settingsHomeScroll = key(accountKey, state.authGeneration) { rememberScrollState() }
    val drawer = key(state, state.logged, state.authGeneration) { rememberDrawerState(DrawerValue.Closed) }
    BindMultiSelectDrawerEffect(multiSelectDeleteMode, drawer)

    fun leaveSelection() = leaveWorkspaceSelection(navigation, drawer, scope)

    fun revealDestinationChat() = revealWorkspaceDestinationChat(navigation, searchState, drawer, scope)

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
            access::canEditTarget,
            roomScope = { target -> access.roomSlot(target)?.let(groups::attachmentScope) },
            profileAccess = { it.botProfile?.let(api.nativeGateway::phoneProfileAccess) },
        ) { owner, files ->
            access.canEditTarget(owner) && owner.addDraftAttachments(files, attachmentStore::hasFile)
        }
    RootAttachmentCleanupEffect(ctx, prefs, api, accountKey, attachmentStore, groups, workgroupStore)

    // ------------------------------------------------------------ 持久化

    val persistence =
        rememberWorkspacePersistenceCoordinator(
            prefs = prefs,
            state = state,
            accountKey = accountKey,
            saveReadingPosition = access::saveReadingPositionNow,
        )

    // ------------------------------------------------------------ 基础动作

    val lifecycle =
        rememberRootWorkspaceLifecycleOwner(
            context = ctx,
            activity = activity,
            api = api,
            state = state,
            wave2 = wave2,
            sprint = sprint,
            profiles = profiles,
            groups = groups,
            inboxState = inboxState,
            saveReadingPosition = access::saveReadingPositionNow,
            onSignOut = onSignOut,
        )
    BindWorkspaceLifecycleObservers(activity, dashboardAccount, wave2, lifecycle)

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
                        botPreferences.activeProfile ?: primaryBot,
                        initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
                        serverToLogin = originKey,
                    )
            },
            onFailureHint = { failure -> state.hint = failure },
        )
    BindListeningTtsEffect(ctx, accountKey, state, wave2, lifecycle::handle401)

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
                    includeExternalChannels = directoryFilters.includeExternalChannels,
                    verifiedRoutes = verifiedRoutes,
                    forkLinks = forkLinks,
                ),
            onUnauthorized = lifecycle::handle401,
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
    val mobileActions =
        rememberMobileActionChat(
            dashboardAccount,
            notice = { showMobileActionNoticeIfLogged(state, it) },
        ) { profile, newChat ->
            planRootMobileActionChat(
                dashboardAccount = dashboardAccount,
                profile = profile,
                newChat = newChat,
                navigation = navigation,
                parity = parity,
                inboxState = inboxState,
                state = state,
                profiles = profiles,
                sprint = sprint,
                groups = groups,
                botPreferences = botPreferences,
                persistence = persistence,
                wave2 = wave2,
                drawer = drawer,
                scope = scope,
                canEditTarget = access::canEditTarget,
                isSessionDenied = access::isSessionDenied,
                revealDestinationChat = ::revealDestinationChat,
            )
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
            roomSlot = access::roomSlot,
            hasPendingGroupEvent = { inboxState.requestedGroupEvent != null },
            onUnauthorized = lifecycle::handle401,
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
            botPreferences = botPreferences,
            personalAccess = personalAccess,
            wave2 = wave2,
            groups = groups,
            access = access,
            directoryOwner = directoryOwner,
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
                        persistence = persistence,
                        localSearch = localSearch,
                        workgroupStore = workgroupStore,
                        resultInbox = resultInbox,
                        wave2 = wave2,
                        parity = parity,
                        directoryOwner = directoryOwner,
                        captureSubagents = directoryOwner::captureSubagents,
                        watchSubagents = directoryOwner::watchSubagents,
                        fetchTitle = directoryOwner::fetchTitle,
                        handle401 = lifecycle::handle401,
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
                        persistence = persistence,
                        localSearch = localSearch,
                        attachmentStore = attachmentStore,
                        wave2 = wave2,
                        parity = parity,
                        chatContracts = chatContracts,
                        access = access,
                        directoryOwner = directoryOwner,
                        branchPrefs = ::branchPrefs,
                        captureSubagents = directoryOwner::captureSubagents,
                        handle401 = lifecycle::handle401,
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
                        inputHistoryFor = access::inputHistoryFor,
                        handle401 = lifecycle::handle401,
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
    TurnOrchestratorLifecycleEffect(directoryPollingRef, directoryPolling, turnOrchestrator, ::currentTurnLivePolicy)

    val sessionNavigation =
        rememberRootSessionNavigation(
            state = state,
            scope = scope,
            access = access,
            directoryOwner = directoryOwner,
            taskAccess = taskAccess,
            persistence = persistence,
            groups = groups,
            profiles = profiles,
            botPreferences = botPreferences,
            sprint = sprint,
            navigation = navigation,
            conversationReads = conversationReads.reads,
            watchSubagents = { s -> directoryOwner.watchSubagents(s) },
            observeDirectorySession = turnCommands::observeDirectorySession,
            setRequestedLocation = inboxState::requestLocation,
            revealDestinationChat = ::revealDestinationChat,
        )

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

    fun openGroup(room: HostedGroupRoom): Boolean = sessionNavigation.openGroup(room)

    val meetingController =
        rememberWorkgroupMeetingController(
            groupState = groupWorkgroup,
            workgroupStore = workgroupStore,
            groups = groups,
            appState = state,
            canDisplayProfile = access::canDisplayProfile,
            openGroup = ::openGroup,
            revealDestinationChat = ::revealDestinationChat,
            persist = persistence::persist,
        )

    fun showMeeting(
        origin: WorkgroupOrigin,
        suggested: WorkgroupProposal?,
    ) = meetingController.showMeeting(origin, suggested, access.roomSlot(state.current))

    fun switchTo(key: String) {
        sessionNavigation.switchTo(key)
    }

    val libraryActions =
        buildRootLibraryActions(
            accountLibrary = accountLibrary,
            parity = parity,
            taskAccess = taskAccess,
            minimal = minimal,
            openGroup = ::openGroup,
            inboxState = inboxState,
            revealDestinationChat = ::revealDestinationChat,
            sessionNavigation = sessionNavigation,
        )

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
            instanceUsesRoute = instanceUsesRoute,
            networkEpoch = network.epoch,
            canListSessions = access::canListSessions,
            selectDirectorySession = { entry, skipObserve -> sessionNavigation.selectDirectorySession(entry, skipObserve = skipObserve) },
            sessionOpener = sessionNavigation,
            revealDestinationChat = ::revealDestinationChat,
            requestLocation = inboxState::requestLocation,
            handle401 = lifecycle::handle401,
        )

    // ------------------------------------------------------------ 冷启动恢复

    val coldStartRestore =
        rememberRootColdStartRestore(
            prefs = prefs,
            accountKey = accountKey,
            state = state,
            scope = scope,
            access = access,
            directoryOwner = directoryOwner,
            persistence = persistence,
            groups = groups,
            profiles = profiles,
            personalAccess = personalAccess,
            sprint = sprint,
            watchSubagents = { s -> directoryOwner.watchSubagents(s) },
            holdDesktopDelivery = turnCommands::holdDesktopDelivery,
            startNativeRestoring = turnCommands::restorePending,
        )

    // ------------------------------------------------------------ 副作用

    CloseStoresEffect(groups, profiles)
    LoggedSessionEffectGate(state.logged) {
        RootSessionCheckAndInboxEffect(activity, api, state, resultInbox, lifecycle::handle401)
        val selectedOrigin = activity.dashboard.servers.firstOrNull { it.origin == api.origin }
        RootProfileAndRestoreObserversEffect(
            lifecycleOwner = activity,
            state = state,
            profiles = profiles,
            inviteGroup = groupWorkgroup.inviteGroup,
            verifiedRoutes = verifiedRoutes,
            networkRevision = networkRevision,
            nextProfile = botPreferences.activeProfile,
            selectedBotFilter = directoryFilters.selectedBotFilter,
            directoryOwner = directoryOwner,
            historyLoader = historyLoader,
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
            canDisplayProfile = access::canDisplayProfile,
            canListSessions = access::canListSessions,
            canChat = access::canChat,
            onRestoreDefaultBot = {
                restoreDefaultComposerIfVerified(
                    state = state,
                    prefs = prefs,
                    accountKey = accountKey,
                    profiles = profiles,
                    groups = groups,
                    inviteGroup = groupWorkgroup.inviteGroup,
                    nextRoute = access::nextRoute,
                )
            },
            onClearRevokedSearchMatches = {
                searchState.clearRevokedSearchMatches(access::canDisplayProfile, access::canListSessions)
            },
            onClearNextProfile = botPreferences::clearActiveProfile,
            onClearSelectedBotFilter = directoryFilters::clearBotFilter,
            onUnauthorized = lifecycle::handle401,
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
            preferredBot = botPreferences.activeProfile,
            connectionState = connectionState,
            branchPrefs = ::branchPrefs,
            onUnauthorized = lifecycle::handle401,
        )
        RootQueueDispatchEffect(
            lifecycleOwner = activity,
            api = api,
            state = state,
            taskAccess = taskAccess,
            sprint = sprint,
            directoryOwner = directoryOwner,
            activeProfiles = activeProfiles,
            directoryRouter = directoryRouter,
            transcripts = transcripts,
            directoryPolling = directoryPolling,
            verifiedRoutes = verifiedRoutes,
            networkRevision = networkRevision,
            networkEpoch = network.epoch,
            canChat = access::canChat,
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
            activeProfiles = activeProfiles,
            directoryRouter = directoryRouter,
            observationCoordinator = observationCoordinator,
            historyLoader = historyLoader,
            directoryPolling = directoryPolling,
            transcripts = transcripts,
            verifiedRoutes = verifiedRoutes,
            networkRevision = networkRevision,
            primaryBot = primaryBot,
            canListSessions = access::canListSessions,
            onDirectorySession = sessionNavigation::directorySession,
            onInspectInterrupted = { s, turn, manual -> turnCommands.inspectInterrupted(s, turn, manual = manual) },
            onUnauthorized = lifecycle::handle401,
        )
    }

    // 输入区提示 2.5s 自动消失
    AutoDismissHintEffect(state)

    // ------------------------------------------------------------ 布局

    val session = state.current
    val webDraft = rememberWebDraftDelivery(accountKey, state, session, taskAccess, attachmentIntake)
    val historyVisibility = computeSessionHistoryVisibility(session, historyLoader, access)
    val showSessionHistory = historyVisibility.showSessionHistory
    val mixedForkHistory = historyVisibility.mixedForkHistory
    val showVerifiedHistory = historyVisibility.showVerifiedHistory
    RootSessionHistorySyncEffects(
        session = session,
        state = state,
        profiles = profiles,
        localSearch = localSearch,
        historyLoader = historyLoader,
        coldStartRestore = coldStartRestore,
        access = access,
        visibility = historyVisibility,
    )
    val currentRoomSlot = access.roomSlot(session)
    val currentRoom = currentRoomSlot?.let(groups::roomForDraft)
    // A setup question has no implicit recipient. Only an empty, authorized private composer
    // in a single-site workspace can offer a direct placement. The user must still tap Add.
    val firstQuestionUi =
        evaluateFirstQuestionPlacement(
            sharedContent = sharedContent,
            state = state,
            api = api,
            dashboardAccount = dashboardAccount,
            dashboard = activity.dashboard,
            accountInfo = connectionState.accountInfo,
            profiles = profiles,
            groups = groups,
            access = access,
            navigation = navigation,
            session = session,
            currentRoom = currentRoom,
        )
    val firstQuestionHost = firstQuestionUi.host
    val shareLocale = firstQuestionUi.shareLocale
    val directQuestion = firstQuestionUi.direct
    val inlineQuestion = firstQuestionUi.inline
    GroupRoomSheetSyncEffect(
        groupState = groupWorkgroup,
        appState = state,
        currentRoom = currentRoom,
        groups = groups,
        canDisplayProfile = access::canDisplayProfile,
    )
    val phonePersistence =
        rememberPhoneEditorPersistence(
            activity = activity,
            api = api,
            accountKey = accountKey,
            prefs = prefs,
            state = state,
            session = session,
            showVerifiedHistory = showVerifiedHistory,
            groups = groups,
            sprint = sprint,
            access = access,
        )
    val activeChatProfile = session.botProfile ?: primaryBot
    val chatConnection = activeChatProfile?.let(chatConnections::get)
    val foreground by activity.lifecycle.currentStateFlow.collectAsState()
    ForegroundCapabilityRefreshEffect(
        lifecycle = activity.lifecycle,
        logged = state.logged,
        authGeneration = state.authGeneration,
        activeChatProfile = activeChatProfile,
        showSessionHistory = showSessionHistory,
        directoryVerified = profiles.directoryVerified,
        networkRevision = networkRevision,
        chatConnection = chatConnection,
        refreshCapabilities = { profile, includeDetails ->
            directoryOwner.refreshCapabilities(profile, includeDetails = includeDetails)
        },
    )
    val choicesState = rememberRootChatChoicesState(session, state.authGeneration)
    val controlSync =
        rememberRootChatControlSync(
            choicesState = choicesState,
            state = state,
            session = session,
            activeChatProfile = activeChatProfile,
            currentRoom = currentRoom,
            showVerifiedHistory = showVerifiedHistory,
            networkRevision = networkRevision,
            chatConnection = chatConnection,
            capabilitySnapshots = capabilitySnapshots,
            profiles = profiles,
            sprint = sprint,
            taskAccess = taskAccess,
            scope = scope,
            resources = activity::currentHermesResources,
            access = access,
            refreshCapabilities = { profile, includeDetails, manual ->
                directoryOwner.refreshCapabilities(profile, includeDetails = includeDetails, manual = manual)
            },
            handle401 = lifecycle::handle401,
        )
    val pendingChoice = controlSync.pendingChoice
    val libraryRoute = access.nextRoute().takeIf(access::canDisplayProfile)
    val branchCount =
        rememberRootBranchCount(
            state = state,
            libraryRoute = libraryRoute,
            profiles = profiles,
            canDisplayProfile = access::canDisplayProfile,
            branchPrefs = ::branchPrefs,
        )
    val toolsEditable = access.canEditTarget(session) && session.allowsTaskTools()
    val transcriptAvailable =
        resolveTranscriptAvailable(
            currentRoom = currentRoom,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            canDisplayProfile = access::canDisplayProfile,
        )
    val timelineReading =
        rememberTimelineReading(
            context = ctx,
            api = api,
            state = state,
            accountKey = accountKey,
            session = session,
            sprint = sprint,
            taskAccess = taskAccess,
            showVerifiedHistory = showVerifiedHistory,
            access = access,
            historyLoader = historyLoader,
            onUnauthorized = lifecycle::handle401,
            resources = activity::currentHermesResources,
        )
    val linkPreviews =
        rememberSessionLinkPreviews(
            api = api,
            analytics = wave2.analytics,
            scope = scope,
            timelineReading = timelineReading,
            showVerifiedHistory = showVerifiedHistory,
            session = session,
            taskAccess = taskAccess,
            state = state,
            onUnauthorized = lifecycle::handle401,
        )

    fun revealQuestion(location: TimelineLocation?) {
        timelineReading.revealQuestion(location, inboxState::requestLocation)
    }

    val transcriptTools =
        rememberRootTranscriptToolController(
            state = state,
            session = session,
            currentRoom = currentRoom,
            currentRoomSlot = currentRoomSlot,
            groups = groups,
            transcriptAvailable = transcriptAvailable,
            access = access,
            historyLoader = historyLoader,
        )

    val inboxItems = rememberInboxItems(state, groups, access::canDisplayProfile, taskAccess, taskAccess::sessionHidden)
    val pendingGroups = pendingGroupsFor(inboxItems, minimal)
    val pendingGroupBanner: @Composable () -> Unit = { PendingGroupBanner(pendingGroups, inboxState, minimal) }
    val scheduleProfile = currentRoom?.profile ?: session.botProfile ?: access.nextRoute()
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
            onScheduleCacheChanged = { connectionState.scheduleCacheRevision++ },
            roomSlot = access::roomSlot,
            inputHistoryGrant = access::inputHistoryGrant,
            canDisplayProfile = access::canDisplayProfile,
            isSessionDenied = access::isSessionDenied,
        )

    fun entryMatchesCurrent(entry: DirectorySession): Boolean =
        directoryRouter.identityIndex().findLocalSession(entry, state.sessions.values) === state.current

    fun localSnapshot(target: SessionState): UnreadSnapshot =
        resultAccess.localSnapshot(target, state, directoryRouter, access::canListSessions)

    fun openLocalEntry(entry: ConversationReads.Entry): Boolean = sessionNavigation.openLocalEntry(entry)

    RootRelayNotificationEffect(
        activity = activity,
        dashboardAccount = dashboardAccount,
        state = state,
        profiles = profiles,
        taskAccess = taskAccess,
        scheduleNavigation = scheduleNavigation,
        inboxState = inboxState,
        directoryRouter = directoryRouter,
        resultAccess = resultAccess,
        sessionNavigation = sessionNavigation,
        canListSessions = access::canListSessions,
        isSessionDenied = access::isSessionDenied,
    )
    RootQuickReplyReturnEffect(
        activity = activity,
        dashboardAccount = dashboardAccount,
        state = state,
        profiles = profiles,
        taskAccess = taskAccess,
        scheduleNavigation = scheduleNavigation,
        noticeOpenings = inboxState.noticeOpenings,
        canListSessions = access::canListSessions,
        isSessionDenied = access::isSessionDenied,
        sessionOpener = sessionNavigation,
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
        canListSessions = access::canListSessions,
        isSessionDenied = access::isSessionDenied,
        localSnapshot = ::localSnapshot,
        openLocalEntry = ::openLocalEntry,
        sessionOpener = sessionNavigation,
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
            canChat = access::canChat,
            canListSessions = access::canListSessions,
            canEditTarget = access::canEditTarget,
            canDisplayProfile = access::canDisplayProfile,
            isSessionDenied = access::isSessionDenied,
            currentForkParentMap = { access.currentForkParentMap() },
            openBotDraft = { target, auth -> openBotDraft(target, auth) },
            sessionOpener = sessionNavigation,
            selectGroup = ::selectGroup,
            draftForGroup = ::draftForGroup,
            revealDestinationChat = ::revealDestinationChat,
            handle401 = lifecycle::handle401,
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
        canDisplayProfile = access::canDisplayProfile,
        canListSessions = access::canListSessions,
        isSessionDenied = access::isSessionDenied,
        localSnapshot = ::localSnapshot,
        evictUnavailablePhysicalSession = directoryOwner::evictUnavailablePhysicalSession,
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
        canChat = access::canChat,
        isSessionDenied = access::isSessionDenied,
        localSnapshot = ::localSnapshot,
        openLocalEntry = ::openLocalEntry,
        sessionOpener = sessionNavigation,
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
    val roomProfile = currentRoom?.profile ?: session.botProfile ?: access.nextRoute() ?: primaryBot
    val forkHandle =
        rememberRootForkHandle(
            state = state,
            session = session,
            prefs = prefs,
            api = api,
            taskAccess = taskAccess,
            forkLinks = forkLinks,
            branchPrefs = ::branchPrefs,
        )
    val forkAction = forkHandle.forkAction
    val forkContext = forkHandle.forkContext
    val forkState = forkHandle.forkState
    val planSubmitter =
        remember(state, profiles, taskAccess, directoryRouter, persistence, api, accountKey, turnOrchestrator) {
            createParallelPlanSubmitter(
                state = state,
                profiles = profiles,
                taskAccess = taskAccess,
                directoryRouter = directoryRouter,
                persistence = persistence,
                branchPrefs = ::branchPrefs,
                canChat = access::canChat,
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
            canChat = access::canChat,
            canEditTarget = access::canEditTarget,
            onNextProfile = { profile ->
                botPreferences.selectOrClear(profile)
            },
            sessionOpener = sessionNavigation,
            revealDestinationChat = ::revealDestinationChat,
            handle401 = lifecycle::handle401,
        )

    val homeMotion = rememberSlidingMotion(navigation.tab.ordinal)
    val homeNav =
        rememberRootHomeNavigationOwner(
            activity = activity,
            state = state,
            navigation = navigation,
            scheduleNavigation = scheduleNavigation,
            searchState = searchState,
            parity = parity,
            taskAccess = taskAccess,
            accountLibrary = accountLibrary,
            botPreferences = botPreferences,
            wave2 = wave2,
            sessionNavigation = sessionNavigation,
            access = access,
            drawer = drawer,
            inboxState = inboxState,
            scope = scope,
            leaveFork = forkAction::leave,
            switchTo = ::switchTo,
            revealDestinationChat = ::revealDestinationChat,
        )
    homeNav.PendingStandardModeHost()

    RootHiddenResultAndRoomsHost(
        inboxState = inboxState,
        coordinator = resultCoordinator,
        resultInbox = resultInbox,
        groups = groups,
        navigation = navigation,
        minimal = minimal,
        pendingGroups = pendingGroups,
        canDisplayProfile = access::canDisplayProfile,
        changeMode = homeNav::changeMode,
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
        chooseRecentPrivate = homeNav::chooseRecentPrivate,
        savePhoneEditor = phonePersistence.savePhoneEditor,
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
        startupProfiles = phonePersistence.startupProfiles,
        sprint = sprint,
        personalAccess = personalAccess,
        taskAccess = taskAccess,
        groups = groups,
        resultLock = resultCoordinator.resultLock,
        foreground = foreground,
        canDisplayProfile = access::canDisplayProfile,
        isSessionDenied = access::isSessionDenied,
        roomSlot = access::roomSlot,
        saveReadingPositionNow = access::saveReadingPositionNow,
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
        isSessionDenied = access::isSessionDenied,
        sessionOpener = sessionNavigation,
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
                sprint.forgetDeletedSessions(profile, removed, batchLogin, lifecycle::handle401)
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
                    currentForkChildKeys = { access.currentForkChildKeys() },
                    currentForkParentMap = { access.currentForkParentMap() },
                    currentArchivedEntries = access::currentArchivedEntries,
                    clearSearchMatchesForKeys = searchState::clearSearchMatchesForKeys,
                    onNewChat = ::newChat,
                )
            },
            unauthorized = lifecycle::handle401,
            expectedAuth = batchLogin,
        )

    homeNav.BackToMessagesHandler(multiSelectDeleteMode, workspace, drawer, groupWorkgroup)
    val updatePanel = rememberRootUpdatePanelState(api.origin.toString(), state.authGeneration)
    val taskPreview = rememberWorkspaceTaskPreviewController(navigation, workspace, taskAccess)
    taskPreview.Sheet()

    fun hasPendingReview(): Boolean =
        taskPreview.isOpen ||
            groupWorkgroup.hasPendingOverlay ||
            activity.pendingParityAction != null ||
            activity.assistDraft != null ||
            accountLibrary.hasPendingDraft ||
            sharedContent.receiverVisible(firstQuestionUi.showPicker()) ||
            approvalMemberId != null ||
            sprint.pendingModelConfirmFor(session) != null ||
            navigation.pendingStandard != null ||
            accountSwitch.isSwitching ||
            updatePanel.open ||
            inboxState.showResults ||
            inboxState.openResult != null ||
            inboxState.requestedResult != null ||
            transcriptTools.isOpen

    val guidance =
        rememberRootGuidanceHost(
            parity = parity,
            state = state,
            profiles = profiles,
            navigation = navigation,
            session = session,
            currentRoom = currentRoom,
            showSessionHistory = showSessionHistory,
            multiSelectDeleteMode = multiSelectDeleteMode,
            inboxState = inboxState,
            wave2 = wave2,
            hasPendingReview = ::hasPendingReview,
        )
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
                taskPreview.isOpen ||
                parity.review != null ||
                inboxState.openResult != null ||
                transcriptTools.isOpen ||
                wave2.splitState.activePane != null ||
                minimal &&
                workspace == null,
        onSelect = homeNav::navigateTab,
        onSearch = homeNav::openSearch,
        onDirectory = homeNav::openShortcuts,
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
            val minimalBlocked =
                minimal && (currentRoom != null || session.hostedRoomKey != null || isExternalChannelSource(session.sourceChannel))
            val projectAccess =
                createRootProjectSessionAccess(
                    api = api,
                    state = state,
                    profiles = profiles,
                    sprint = sprint,
                    wave2 = wave2,
                    directoryPolling = directoryPolling,
                    uiAuth = uiAuth,
                    canListSessions = access::canListSessions,
                )
            val catalog =
                rememberInboxProjects(
                    api.nativeGateway,
                    profiles,
                    verifiedRoutes,
                    projectAccess,
                    required = navigation.page == HomePage.Projects || navigation.projectFilter != null || drawer.isOpen,
                    onUnauthorized = { lifecycle.handle401(uiAuth) },
                )
            DisposableEffect(searchState, catalog) {
                searchState.bindProjectCatalog(catalog)
                onDispose { searchState.clearProjectCatalog(catalog) }
            }
            val widget = rememberWorkspaceWidgetEnabled(activity, dashboardAccount)
            val showFeed = navigation.page != HomePage.Chat
            val wideRecents =
                supportsPersistentRecents(
                    HermesDesign.windowProfile.metrics.viewportWidthDp,
                    minimal,
                    workspace != null || multiSelectDeleteMode || transcriptTools.isOpen || wave2.splitState.activePane != null,
                )
            val needsDrawerCounts =
                !minimal &&
                    (
                        !compactChat ||
                            workspace != null ||
                            drawer.isOpen ||
                            drawer.targetValue == DrawerValue.Open ||
                            navigation.adjacentRequest != null
                    )
            val feedController =
                rememberRootMessageFeed(
                    state = state,
                    api = api,
                    dashboard = activity.dashboard,
                    profiles = profiles,
                    groups = groups,
                    sprint = sprint,
                    wave2 = wave2,
                    organization = organization,
                    markers = markers,
                    archives = archives,
                    taskAccess = taskAccess,
                    batchAccess = batchAccess,
                    directoryOwner = directoryOwner,
                    searchHost = searchHost,
                    resultAccess = resultAccess,
                    sessionNavigation = sessionNavigation,
                    turnCommands = turnCommands,
                    groupWorkgroup = groupWorkgroup,
                    navigation = navigation,
                    accountSwitch = accountSwitch,
                    inboxItems = inboxItems,
                    inboxState = inboxState,
                    currentRoom = currentRoom,
                    verifiedRoutes = verifiedRoutes,
                    forkLinks = forkLinks,
                    networkOnline = networkOnline,
                    networkRestricted = networkRestricted,
                    needsFeed = widget || showFeed || needsDrawerCounts,
                    canDisplayProfile = access::canDisplayProfile,
                    canListSessions = access::canListSessions,
                    isSessionDenied = access::isSessionDenied,
                    localSnapshot = ::localSnapshot,
                    entryMatchesCurrent = ::entryMatchesCurrent,
                    revealDestinationChat = ::revealDestinationChat,
                    onOpenServerSettings = {
                        workspace =
                            HermesWorkspace.Settings(
                                profile = botPreferences.activeProfile ?: primaryBot,
                                initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
                            )
                    },
                    onUnauthorized = lifecycle::handle401,
                )
            val currentInbox by rememberUpdatedState(inboxItems)
            val currentFeed by rememberUpdatedState(feedController.feed)
            homeNav.KeyboardAdjacentNavigationEffect(
                uiAuth = uiAuth,
                session = session,
                currentFeedProvider = { currentFeed },
                hasPendingReview = ::hasPendingReview,
                saveReadingPositionNow = access::saveReadingPositionNow,
                openMessage = feedController.openMessage,
            )
            val handoffHost =
                rememberRootForegroundHandoffHost(
                    activity = activity,
                    scope = scope,
                    dashboardAccount = dashboardAccount,
                    api = api,
                    state = state,
                    profiles = profiles,
                    taskAccess = taskAccess,
                    navigation = navigation,
                    scheduleNavigation = scheduleNavigation,
                    parity = parity,
                    wave2 = wave2,
                    drawer = drawer,
                    inboxState = inboxState,
                    resultLock = resultCoordinator.resultLock,
                    mobileActions = mobileActions,
                    access = access,
                    session = session,
                    currentRoom = currentRoom,
                    foreground = foreground,
                    verifiedRoutes = verifiedRoutes,
                    minimal = minimal,
                    uiAuth = uiAuth,
                    multiSelectDeleteMode = multiSelectDeleteMode,
                    currentFeed = currentFeed,
                    canChangeTab = homeNav::canChangeTab,
                    hasPendingReview = ::hasPendingReview,
                    openBotDraft = { target, auth -> openBotDraft(target, auth) },
                    leaveFork = forkAction::leave,
                    revealDestinationChat = ::revealDestinationChat,
                )
            val mobileHandoffs = handoffHost.mobileHandoffs
            val handoffCoordinator = handoffHost.coordinator
            val activityPreview =
                taskPreview.bindActivityPreview(
                    uiAuth = uiAuth,
                    state = state,
                    profiles = profiles,
                    taskAccess = taskAccess,
                    navigation = navigation,
                    scheduleNavigation = scheduleNavigation,
                    parity = parity,
                    groups = groups,
                    transcripts = transcripts,
                    inboxState = inboxState,
                    resultAccess = resultAccess,
                    resultCoordinator = resultCoordinator,
                    feedController = feedController,
                    handoffCoordinator = handoffCoordinator,
                    currentInbox = { currentInbox },
                    currentFeed = { currentFeed },
                    canListSessions = access::canListSessions,
                    hasPendingReview = ::hasPendingReview,
                    entryMatchesCurrent = ::entryMatchesCurrent,
                )

            directoryContent = { tab ->
                RootDirectoryWorkspaceHost(
                    tab = tab,
                    feedController = feedController,
                    api = api,
                    profiles = profiles,
                    state = state,
                    sprint = sprint,
                    directoryOwner = directoryOwner,
                    accountLibrary = accountLibrary,
                    inboxItems = inboxItems,
                    mobileHandoffs = mobileHandoffs,
                    results = resultAccess.resultEntries,
                    verifiedRoutes = verifiedRoutes,
                    onSearch = { parity.commandPaletteController.open() },
                    onOpenModule = parity::openRoute,
                    onOpenResult = resultCoordinator::showResultDetails,
                    onOpenMobileHandoff = activityPreview::openMobileHandoff,
                    onOpenPrompt = { activityPreview.previewTask(it) },
                    onOpenRun = activityPreview::previewRun,
                    onPreviewPrompt = { activityPreview.previewTask(it.target) },
                    onPreviewRun = activityPreview::previewRun,
                    onOpenSchedule = { owner -> homeNav.openAuthorizedSchedule(owner, uiAuth) },
                    onOpenLibrary = { artifact -> homeNav.openAuthorizedLibrary(artifact, uiAuth) },
                    onOpenProjects = navigation::openProjects,
                    onBack = navigation::closeWorkspace,
                )
            }
            WorkspaceWidgetBridge(
                activity = activity,
                account = dashboardAccount,
                ready = profiles.directoryVerified,
                denied = profiles.directoryDenied || profiles.loginExpired,
                preferred = access.nextRoute(),
                bots = feedController.botFilterOptions.filter { access.canChat(it.profile) },
                rows = feedController.feed,
                inbox = inboxItems,
                minimal = minimal,
                unread = feedController.totals.count,
                canOpen = { scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane() },
                onMessages = {
                    homeNav.backToMessages()
                    homeNav.navigateTab(HomeTab.Conversations)
                },
                onNewChat = { openBotDraft(it, uiAuth) },
                onOpen = feedController.openMessage,
                visible = widget,
            )
            if (showFeed) {
                RootMobileHomeFeedHost(
                    navigation = navigation,
                    usageMode = usageMode,
                    state = state,
                    api = api,
                    dashboard = activity.dashboard,
                    accountKey = accountKey,
                    homeState = homeState,
                    groups = groups,
                    profiles = profiles,
                    botPreferences = botPreferences,
                    botCreator = botCreator,
                    groupPresets = groupPresets,
                    groupPeers = groupPeers,
                    organization = organization,
                    markers = markers,
                    feedController = feedController,
                    groupRoomRefresh = groupRoomRefresh,
                    directoryOwner = directoryOwner,
                    handoffCoordinator = handoffCoordinator,
                    mobileHandoffs = mobileHandoffs,
                    handoffAccountReady = handoffHost::accountReady,
                    canShowHandoff = handoffHost::canShow,
                    resultLock = resultCoordinator.resultLock,
                    wave2 = wave2,
                    sprint = sprint,
                    personalAccess = personalAccess,
                    persistence = persistence,
                    taskAccess = taskAccess,
                    accountLibrary = accountLibrary,
                    workspaces = workspaces,
                    localSearch = localSearch,
                    searchHost = searchHost,
                    searchState = searchState,
                    parity = parity,
                    catalog = catalog,
                    projectAccess = projectAccess,
                    scheduleNavigation = scheduleNavigation,
                    workspace = workspace,
                    onOpenWorkspace = { workspace = it },
                    verifiedRoutes = verifiedRoutes,
                    nextRoute = access::nextRoute,
                    openBotDraft = { target, auth -> openBotDraft(target, auth) },
                    openGroup = ::openGroup,
                    showMeeting = ::showMeeting,
                    revealDestinationChat = ::revealDestinationChat,
                    navigateTab = homeNav::navigateTab,
                    creationModels = lifecycle::creationModels,
                    pendingGroupBanner = pendingGroupBanner,
                    localSnapshot = ::localSnapshot,
                    openLocalEntry = ::openLocalEntry,
                    canDisplayProfile = access::canDisplayProfile,
                    canListSessions = access::canListSessions,
                    canChat = access::canChat,
                    onUnauthorized = lifecycle::handle401,
                )
            } else if (minimalBlocked) {
                HiddenDestination(
                    back = { navigation.page = HomePage.History },
                    standard = { homeNav.changeMode(UsageMode.Standard, keepDestination = true) },
                )
            } else {
                RootSessionDrawerHost(
                    palette = p,
                    state = state,
                    accountKey = accountKey,
                    homeState = homeState,
                    dashboard = activity.dashboard,
                    profiles = profiles,
                    botPreferences = botPreferences,
                    groups = groups,
                    organization = organization,
                    markers = markers,
                    directoryOwner = directoryOwner,
                    directoryFilters = directoryFilters,
                    feedController = feedController,
                    catalog = catalog,
                    navigation = navigation,
                    scheduleNavigation = scheduleNavigation,
                    drawer = drawer,
                    wave2 = wave2,
                    parity = parity,
                    taskAccess = taskAccess,
                    batchAccess = batchAccess,
                    localSearch = localSearch,
                    searchHost = searchHost,
                    resultAccess = resultAccess,
                    resultCoordinator = resultCoordinator,
                    inboxItems = inboxItems,
                    inboxState = inboxState,
                    mobileHandoffs = mobileHandoffs,
                    currentRoom = currentRoom,
                    workspace = workspace,
                    onOpenWorkspace = { workspace = it },
                    verifiedRoutes = verifiedRoutes,
                    primaryBot = primaryBot,
                    libraryRoute = libraryRoute,
                    forkLinks = forkLinks,
                    minimal = minimal,
                    wideRecents = wideRecents,
                    multiSelectDeleteMode = multiSelectDeleteMode,
                    networkOnline = networkOnline,
                    networkRestricted = networkRestricted,
                    nextRoute = access::nextRoute,
                    onNewChat = ::newChat,
                    onNavigateTab = homeNav::navigateTab,
                    onLeaveFork = forkAction::leave,
                    onLeaveSelection = ::leaveSelection,
                    canDisplayProfile = access::canDisplayProfile,
                    canListSessions = access::canListSessions,
                ) { openSidebar ->
                    val keyboardOwner = taskAccess.locate(session)
                    val shortcutLocale by rememberUpdatedState(LocalHermesLocale.current)
                    val authorizedBotPairs = authorizedBotPairs(verifiedRoutes, profiles.summaries)
                    BoxWithConstraints(
                        Modifier
                            .fillMaxSize()
                            .systemBarsPadding()
                            .imePadding()
                            .hermesExternalKeyboardShortcuts(
                                onAction = { action ->
                                    handleChatExternalShortcut(
                                        action = action,
                                        context = activity,
                                        shortcutLocale = shortcutLocale,
                                        state = state,
                                        session = session,
                                        uiAuth = uiAuth,
                                        minimal = minimal,
                                        drawerOpen = drawer.isOpen,
                                        hasPendingReview = hasPendingReview(),
                                        chatOwnsKeyboard = homeNav.chatOwnsKeyboard(uiAuth, session, ::hasPendingReview),
                                        authorizedBots = authorizedBotPairs,
                                        profiles = profiles,
                                        parity = parity,
                                        taskAccess = taskAccess,
                                        navigation = navigation,
                                        transcriptTools = transcriptTools,
                                        onCloseDrawer = { scope.launch { drawer.close() } },
                                        onToggleSidebar = {
                                            if (drawer.isOpen) scope.launch { drawer.close() } else openSidebar()
                                        },
                                        onNewChat = ::newChat,
                                        onOpenSettings = { homeNav.navigateTab(HomeTab.Management) },
                                        onOpenBotDraft = { target, auth -> openBotDraft(target, auth) },
                                        inStandardMode = homeNav::inStandardMode,
                                    )
                                },
                            ),
                    ) {
                        val chatHeight = maxHeight
                        val splitAvailability =
                            rememberSplitWorkspaceAvailability(
                                maxWidthDp = maxWidth.value,
                                maxHeightDp = chatHeight.value,
                                minimal = minimal,
                                uiAuth = uiAuth,
                                activeChatProfile = activeChatProfile,
                                currentRoom = currentRoom,
                                showVerifiedHistory = showVerifiedHistory,
                                session = session,
                                chatContracts = chatContracts,
                                wave2 = wave2,
                                canChat = access::canChat,
                                handle401 = lifecycle::handle401,
                            )
                        val splitCompactHeight = splitAvailability.compactHeight
                        val splitWindowAllowed = splitAvailability.windowAllowed
                        val availableSplitPanes = splitAvailability.availablePanes
                        val hostedGroupCronTargets = groups.authorizedCronTargets(access::canDisplayProfile)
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
                        val currentGroupManage = groups.manageCapabilitiesIfVisible(currentRoom, access::canDisplayProfile)
                        val currentGroupWorking = currentRoom?.let { groups.history(it).working } == true
                        val (destination, referenceControls) =
                            rememberBoundConversationReferences(
                                referenceAccess = referenceAccess,
                                state = state,
                                session = session,
                                currentRoom = currentRoom,
                                toolsEditable = toolsEditable,
                                chatContracts = chatContracts,
                                navigation = navigation,
                                uiAuth = uiAuth,
                                minimal = minimal,
                                taskAccess = taskAccess,
                                sessionNavigation = sessionNavigation,
                                access = access,
                                handle401 = lifecycle::handle401,
                            )
                        val structuredActions =
                            buildRootStructuredActions(
                                state = state,
                                session = session,
                                currentRoom = currentRoom,
                                minimal = minimal,
                                toolsEditable = toolsEditable,
                                forkContext = forkContext,
                                canInviteGroup = canInviteGroup,
                                canViewGroup = canViewGroup,
                                groupManage = currentGroupManage,
                                destination = destination,
                                referenceControls = referenceControls,
                                transcriptTools = transcriptTools,
                                forkCoordinator = forkCoordinator,
                                groupWorkgroup = groupWorkgroup,
                                taskAccess = taskAccess,
                                openInviteGroup = openInviteGroup,
                            )
                        val authority =
                            resolveChatSessionAuthority(
                                session = session,
                                activeChatProfile = activeChatProfile,
                                currentRoom = currentRoom,
                                uiAuth = uiAuth,
                                showSessionHistory = showSessionHistory,
                                showVerifiedHistory = showVerifiedHistory,
                                networkOnline = networkOnline,
                                networkRestricted = networkRestricted,
                                profiles = profiles,
                                chatContracts = chatContracts,
                                capabilitySnapshots = capabilitySnapshots,
                                sprint = sprint,
                                taskAccess = taskAccess,
                                historyLoader = historyLoader,
                                access = access,
                            )
                        val activeChatRuntimeSummary = authority.activeChatRuntimeSummary
                        val isPrivateAuthority = authority.isPrivateAuthority
                        val currentHistoryFingerprint = authority.currentHistoryFingerprint
                        val authoritativeHistoryCurrent = authority.authoritativeHistoryCurrent
                        val privateIssue = authority.privateIssue
                        val activeParamState = authority.activeParamState
                        val activeContextSummary = authority.activeContextSummary
                        val choices =
                            rememberRootChatSessionChoicesHost(
                                choicesState = choicesState,
                                state = state,
                                session = session,
                                activeChatProfile = activeChatProfile,
                                uiAuth = uiAuth,
                                minimal = minimal,
                                authority = authority,
                                isInGroupRoom = currentRoom != null,
                                showVerifiedHistory = showVerifiedHistory,
                                activeRuntimeIssue = activeChatProfile?.let { capabilitySnapshots[it]?.runtimeIssue },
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
                                canChat = access::canChat,
                                isSessionDenied = access::isSessionDenied,
                                recheckModelChoices = controlSync.recheckModelChoices,
                                requestExplicitControlAttach = controlSync.requestExplicitControlAttach,
                                handle401 = lifecycle::handle401,
                            )
                        val sessionChoices = choices.sessionChoices
                        val openModelParameters = choices.openModelParameters
                        val openContextUsage = choices.openContextUsage
                        val compactActiveSession = choices.compactActiveSession
                        val reviewSessionControl = choices.reviewSessionControl
                        ObserveWave2SessionArtifacts(
                            api = api,
                            state = state,
                            session = session,
                            activeChatProfile = activeChatProfile,
                            currentRoom = currentRoom,
                            showVerifiedHistory = showVerifiedHistory,
                            wave2 = wave2,
                            parity = parity,
                            taskAccess = taskAccess,
                            historyLoader = historyLoader,
                            access = access,
                        )
                        val mentionCandidates = rememberBotMentionCandidates(verifiedRoutes, profiles.summaries, currentRoom)
                        val handoffProfile =
                            activeChatProfile?.takeIf {
                                !minimal && isPrivateAuthority && session.botProfile == it && !session.sessionId.isNullOrBlank()
                            }
                        val sendFromComposer: (String) -> Unit = { text ->
                            turnCommands.send(session, text, fromEditor = true, rememberInput = true)
                        }
                        val startVoiceForCurrentSession =
                            rememberBoundVoiceInput(
                                lifecycle = activity.lifecycle,
                                foregroundReplies = foregroundReplies,
                                state = state,
                                session = session,
                                activeChatProfile = activeChatProfile,
                                currentRoom = currentRoom,
                                uiAuth = uiAuth,
                                profiles = profiles,
                                wave2 = wave2,
                                navigation = navigation,
                                drawerOpen = drawer.isOpen,
                                attachmentIntake = attachmentIntake,
                                turnCommands = turnCommands,
                                access = access,
                                handle401 = lifecycle::handle401,
                            )
                        val controlRoute = taskAccess.routeEpoch
                        val controlTarget = taskAccess.locate(session)
                        val visibleChatTitle =
                            currentRoom?.name
                                ?: session.visiblePrivateTitle(showVerifiedHistory, LocalResources.current)
                        val menuRevision = session.accessRevision

                        fun currentChatItem(): SessionSidebarItem? =
                            resolveCurrentChatSidebarItem(
                                state = state,
                                session = session,
                                uiAuth = uiAuth,
                                menuRevision = menuRevision,
                                currentRoom = currentRoom,
                                showVerifiedHistory = showVerifiedHistory,
                                routes = routes,
                                profiles = profiles,
                                directoryRouter = directoryRouter,
                                taskAccess = taskAccess,
                                editRows = feedController.editRows,
                                isSessionDenied = access::isSessionDenied,
                                canListSessions = access::canListSessions,
                            )
                        ChatSplitPanelOwner(
                            scheduleNavigation = scheduleNavigation,
                            panel =
                                buildChatSidePanelConfig(
                                    uiAuth = uiAuth,
                                    state = state,
                                    session = session,
                                    currentRoom = currentRoom,
                                    minimal = minimal,
                                    showVerifiedHistory = showVerifiedHistory,
                                    showSessionHistory = showSessionHistory,
                                    isPrivateAuthority = isPrivateAuthority,
                                    activeChatProfile = activeChatProfile,
                                    availableSplitPanes = availableSplitPanes,
                                    activeContextSummary = activeContextSummary,
                                    controlRoute = controlRoute,
                                    controlTarget = controlTarget,
                                    compactActiveSession = compactActiveSession,
                                    workspaceOpen = workspace != null,
                                    drawer = drawer,
                                    transcriptOpen = transcriptTools.isOpen,
                                    sprint = sprint,
                                    wave2 = wave2,
                                    taskAccess = taskAccess,
                                    botPreferences = botPreferences,
                                    navigation = navigation,
                                    canChat = access::canChat,
                                    isSessionDenied = access::isSessionDenied,
                                    onOpenUsageAnalytics = { parity.openRoute(ParityRoute.Analytics) },
                                    onOpenCommandCenter = { parity.openRoute(ParityRoute.CommandCenter) },
                                    handle401 = lifecycle::handle401,
                                ),
                            split =
                                buildSplitLayoutState(
                                    accountKey = accountKey,
                                    activeChatProfile = activeChatProfile,
                                    uiAuth = uiAuth,
                                    availableSplitPanes = availableSplitPanes,
                                    verifiedRoutes = verifiedRoutes,
                                    splitSubagentRoster = splitSubagentRoster,
                                    wave2 = wave2,
                                    sprint = sprint,
                                    accountLibrary = accountLibrary,
                                ),
                            backEnabled = workspace == null && !drawer.isOpen && !transcriptTools.isOpen,
                            secondaryPane = { pane, subagentRequest, consumeSubagentRequest, closePane ->
                                SplitSecondaryPaneOwner(
                                    pane = pane,
                                    subagentRequest = subagentRequest,
                                    consumeSubagentRequest = consumeSubagentRequest,
                                    closePane = closePane,
                                    api = api,
                                    accountKey = accountKey,
                                    state = state,
                                    session = session,
                                    uiAuth = uiAuth,
                                    isPrivateAuthority = isPrivateAuthority,
                                    currentRoom = currentRoom,
                                    showVerifiedHistory = showVerifiedHistory,
                                    activeChatProfile = activeChatProfile,
                                    primaryBot = primaryBot,
                                    scheduleProfile = scheduleProfile,
                                    verifiedRoutes = verifiedRoutes,
                                    authorizedBotPairs = authorizedBotPairs,
                                    hostedGroupCronTargets = hostedGroupCronTargets,
                                    authorizedCronRoomWires = authorizedCronRoomWires,
                                    splitSubagentRoster = splitSubagentRoster,
                                    splitWorktrees = splitWorktrees,
                                    activeParamState = activeParamState,
                                    activeContextSummary = activeContextSummary,
                                    controlTarget = controlTarget,
                                    drawer = drawer,
                                    profiles = profiles,
                                    sprint = sprint,
                                    wave2 = wave2,
                                    workspaces = workspaces,
                                    scheduledDrafts = scheduledDrafts,
                                    accountLibrary = accountLibrary,
                                    libraryActions = libraryActions,
                                    directoryPolling = directoryPolling,
                                    historyLoader = historyLoader,
                                    taskAccess = taskAccess,
                                    sessionNavigation = sessionNavigation,
                                    scheduleNavigation = scheduleNavigation,
                                    subagentControlClient = subagentControlClient,
                                    canDisplayProfile = access::canDisplayProfile,
                                    canChangeTab = homeNav::canChangeTab,
                                    isSessionDenied = access::isSessionDenied,
                                    addKanbanQuote = homeNav::addKanbanQuote,
                                    openScheduledInquiry = forkCoordinator::openScheduledInquiry,
                                    handle401 = lifecycle::handle401,
                                )
                            },
                        ) { sidePanel, panelVisible, splitActions ->
                            ChatTopBarOwner(
                                session = session,
                                uiAuth = uiAuth,
                                roomKey = currentRoom?.key,
                                titleUi =
                                    resolveChatTopBarTitleState(
                                        session = session,
                                        currentRoom = currentRoom,
                                        showVerifiedHistory = showVerifiedHistory,
                                        showSessionHistory = showSessionHistory,
                                        activeChatProfile = activeChatProfile,
                                        currentInstanceName = feedController.currentInstanceName,
                                        currentGroupWorking = currentGroupWorking,
                                        minimal = minimal,
                                        compactHeight = splitCompactHeight,
                                        visibleChatTitle = visibleChatTitle,
                                        profiles = profiles,
                                        groups = groups,
                                        state = state,
                                        directoryRouter = directoryRouter,
                                        observationCoordinator = observationCoordinator,
                                        taskSnapshot = resultAccess.taskSnapshot,
                                        taskAccess = taskAccess,
                                        canDisplayProfile = access::canDisplayProfile,
                                        onOpenBotQuickPanel = { bot ->
                                            parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(bot))
                                        },
                                    ),
                                rename =
                                    ChatRenameActions(
                                        currentItem = ::currentChatItem,
                                        mutations = feedController.sidebarMutations,
                                        avatarGrant = profiles::avatarGrant,
                                        canChat = access::canChat,
                                        canShowInlineRename = currentRoom == null && showVerifiedHistory,
                                    ),
                                overflow =
                                    ChatOverflowActions(
                                        onNewChat = ::newChat,
                                        onDirectory = homeNav::openDirectory,
                                        onRecents = openSidebar,
                                        onNavigateTab = homeNav::navigateTab,
                                        actions = structuredActions,
                                        organization = organization,
                                        forkChildKeys = feedController.archivedForkChildKeys,
                                        displaySettings = displaySettings,
                                        parameterState = activeParamState,
                                        onOpenModelParameters = openModelParameters,
                                        contextSummary = activeContextSummary,
                                        onOpenContextUsage = openContextUsage,
                                        rememberBubbleAction =
                                            buildPrivateChatBubbleActionProvider(
                                                activity = activity,
                                                state = state,
                                                session = session,
                                                uiAuth = uiAuth,
                                                currentRoom = currentRoom,
                                                dashboardAccount = dashboardAccount,
                                                botPreferences = botPreferences,
                                                groups = groups,
                                                turnCommands = turnCommands,
                                                resultAccess = resultAccess,
                                                canChat = access::canChat,
                                                canEditTarget = access::canEditTarget,
                                                isSessionDenied = access::isSessionDenied,
                                                roomSlot = access::roomSlot,
                                                localSnapshot = ::localSnapshot,
                                                switchTo = ::switchTo,
                                                revealDestinationChat = ::revealDestinationChat,
                                            ),
                                        toolsSheetExtras = { dismiss ->
                                            ChatSessionToolsExtras(
                                                roomReview = resultAccess.roomResultReview(),
                                                resultEntries = resultAccess.resultEntries,
                                                onShowResult = resultCoordinator::showResultDetails,
                                                activeChatProfile = activeChatProfile,
                                                currentRoom = currentRoom,
                                                showVerifiedHistory = showVerifiedHistory,
                                                showSessionHistory = showSessionHistory,
                                                canDisplayProfile = access::canDisplayProfile,
                                                privateChatReview = resultAccess.privateChatReview(),
                                                editable = access.canEditTarget(session),
                                                allowOpen = {
                                                    state.logged &&
                                                        state.authGeneration == uiAuth &&
                                                        state.current === session
                                                },
                                                onOpenOverlay = parity::openChatOverlay,
                                                onOpenRoute = parity::openRoute,
                                                dismiss = dismiss,
                                            )
                                        },
                                    ),
                                nav =
                                    ChatTopBarNav(
                                        openSidebar = openSidebar,
                                        openSearch = homeNav::openSearch,
                                        onBackToMessages =
                                            resolveChatBackToMessagesAction(
                                                splitActive = wave2.splitState.activePane != null,
                                                scheduleNavigation = scheduleNavigation,
                                                closeSplit = wave2::closeSplit,
                                                canReturnFromChat = navigation.canReturnFromChat(minimal),
                                                backToMessages = homeNav::backToMessages,
                                            ),
                                        searchController = parity.commandPaletteController,
                                    ),
                                transcriptTools = transcriptTools,
                                splitToggle =
                                    buildSplitToggleState(
                                        wave2 = wave2,
                                        scheduleNavigation = scheduleNavigation,
                                        splitWindowAllowed = splitWindowAllowed,
                                        availableSplitPanes = availableSplitPanes,
                                    ),
                                splitActions = splitActions,
                                banner = {
                                    FirstQuestionBannerHost(
                                        placement = firstQuestionHost,
                                        sharedContent = sharedContent,
                                        visible = inlineQuestion,
                                        direct = directQuestion,
                                        shareLocale = shareLocale,
                                        accountLabel = firstQuestionUi::shareAccountLabel,
                                        session = session,
                                        state = state,
                                        canPlace = firstQuestionUi::canPlace,
                                    )
                                },
                            ) { topBarActions ->
                                Box(Modifier.weight(1f).fillMaxWidth()) {
                                    Column(Modifier.fillMaxSize()) {
                                        val weighted = Modifier.weight(1f)
                                        MinimalPendingGroupBanner(minimal, chatHeight, session.live != null, pendingGroupBanner)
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
                                        SessionDeliveryHost(
                                            session = session,
                                            room = currentRoom,
                                            isDenied =
                                                currentRoom == null &&
                                                    !session.placeholderSid &&
                                                    session.sessionId != null &&
                                                    access.isSessionDenied(session),
                                            deniedContent = {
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
                                                        canListSessions = access::canListSessions,
                                                        onUnauthorized = lifecycle::handle401,
                                                        onOpenTarget = { target ->
                                                            openLocalEntry(
                                                                ConversationReads.Entry(target, localSnapshot(target)),
                                                            )
                                                        },
                                                    )
                                                }
                                            },
                                        ) {
                                            val readingGate =
                                                rememberChatReadingGate(
                                                    panelVisible = panelVisible,
                                                    navigation = navigation,
                                                    parity = parity,
                                                    multiSelectDeleteMode = multiSelectDeleteMode,
                                                    scheduleNavigation = scheduleNavigation,
                                                    inboxState = inboxState,
                                                    minimal = minimal,
                                                    hasPendingReview = ::hasPendingReview,
                                                    referenceControls = referenceControls,
                                                    drawer = drawer,
                                                    wave2 = wave2,
                                                    currentRoom = currentRoom,
                                                    showVerifiedHistory = showVerifiedHistory,
                                                    showSessionHistory = showSessionHistory,
                                                    state = state,
                                                    session = session,
                                                    uiAuth = uiAuth,
                                                    access = access,
                                                )
                                            val mayRead = readingGate.mayRead
                                            ChatForegroundMobileBanners(
                                                api = api,
                                                dashboardAccount = dashboardAccount,
                                                activeChatProfile = activeChatProfile,
                                                session = session,
                                                currentRoom = currentRoom,
                                                readingGate = readingGate,
                                                mobileActions = mobileActions,
                                                mobileHandoffs = mobileHandoffs,
                                                feedController = feedController,
                                                resultCoordinator = resultCoordinator,
                                                parity = parity,
                                                state = state,
                                                navigation = navigation,
                                                inboxState = inboxState,
                                                handoffAccountReady = handoffHost::accountReady,
                                                handoffPrivateChat = handoffHost::privateChat,
                                                canShowHandoff = handoffHost::canShow,
                                                canChat = access::canChat,
                                                recoverHandoff = handoffHost::recover,
                                            )
                                            val onConversationDisplayed: @Composable (Boolean) -> Unit = { visible ->
                                                BindChatConversationDisplayed(
                                                    visible = visible,
                                                    readingGate = readingGate,
                                                    activity = activity,
                                                    api = api,
                                                    dashboardAccount = dashboardAccount,
                                                    accountKey = accountKey,
                                                    resultInbox = resultInbox,
                                                    resultAccess = resultAccess,
                                                    state = state,
                                                    session = session,
                                                    uiAuth = uiAuth,
                                                    currentRoom = currentRoom,
                                                    groups = groups,
                                                    access = access,
                                                )
                                            }
                                            val sharing =
                                                buildTranscriptSharing(
                                                    transcriptAvailable = transcriptAvailable,
                                                    minimal = minimal,
                                                    mayRead = mayRead,
                                                    uiAuth = uiAuth,
                                                    state = state,
                                                    session = session,
                                                    currentRoom = currentRoom,
                                                    api = api,
                                                    groups = groups,
                                                    taskAccess = taskAccess,
                                                    accountLibrary = accountLibrary,
                                                    sprint = sprint,
                                                    transcriptTools = transcriptTools,
                                                    historyLoader = historyLoader,
                                                    access = access,
                                                )
                                            val sessionKeys =
                                                resolveActiveChatSessionKeys(
                                                    mayRead = mayRead,
                                                    showVerifiedHistory = showVerifiedHistory,
                                                    currentRoom = currentRoom,
                                                    session = session,
                                                    directoryRouter = directoryRouter,
                                                    currentForkParentMap = { access.currentForkParentMap() },
                                                )
                                            ObserveTimelineProgressiveLoad(
                                                timelineReading = timelineReading,
                                                historySessionId = session.historySessionId,
                                                mayRead = mayRead,
                                                currentRoom = currentRoom,
                                            )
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
                                            ObserveHistoryErrorRecovery(
                                                historyError = session.historyError,
                                                session = session,
                                                parity = parity,
                                                taskAccess = taskAccess,
                                                api = api,
                                                accountKey = accountKey,
                                            )
                                            val activeChatLiveMetrics =
                                                resolveActiveChatLiveMetrics(
                                                    activeChatProfile = activeChatProfile,
                                                    primaryBot = primaryBot,
                                                    activeParamState = activeParamState,
                                                    activeContextSummary = activeContextSummary,
                                                    sprint = sprint,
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
                                                    mayReadNow = readingGate.mayReadNow,
                                                    canEditTarget = access::canEditTarget,
                                                    canChat = access::canChat,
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
                                                    canChat = access::canChat,
                                                    canEditTarget = access::canEditTarget,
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
                                                    handle401 = lifecycle::handle401,
                                                )
                                            val readChild =
                                                buildSubagentReader(
                                                    availableSplitPanes = availableSplitPanes,
                                                    sidePanel = sidePanel,
                                                    activeSplitPane = wave2.splitState.activePane,
                                                    currentRoom = currentRoom,
                                                    showVerifiedHistory = showVerifiedHistory,
                                                    minimal = minimal,
                                                    state = state,
                                                    session = session,
                                                    uiAuth = uiAuth,
                                                    activeChatProfile = activeChatProfile,
                                                    historyLoader = historyLoader,
                                                    scheduleNavigation = scheduleNavigation,
                                                    access = access,
                                                    onOpenSubagentRequest = topBarActions.openSubagentRequest,
                                                )
                                            CompositionLocalProvider(
                                                LocalShelfForkKeys provides feedController.archivedForkChildKeys,
                                                LocalSubagentReader provides readChild,
                                                LocalPromptGuard provides mayReply,
                                                LocalComposerHistory provides access.inputHistoryFor(session),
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
                                                        onUnauthorized = lifecycle::handle401,
                                                        isCurrentTarget = { profile ->
                                                            state.logged &&
                                                                state.authGeneration == uiAuth &&
                                                                state.current === session &&
                                                                !access.isSessionDenied(session) &&
                                                                !historyLoader.crossesForkBoundary(session) &&
                                                                access.canChat(profile)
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
                                                        canDisplayProfile = access::canDisplayProfile,
                                                        isSessionDenied = access::isSessionDenied,
                                                        retryLast = turnCommands::retryLast,
                                                        handle401 = lifecycle::handle401,
                                                    )
                                                ChatScreen(
                                                    p = p,
                                                    session = session,
                                                    access =
                                                        buildChatSessionAccess(
                                                            hint = state.hint,
                                                            showVerifiedHistory = showVerifiedHistory,
                                                            mixedForkHistory = mixedForkHistory,
                                                            showSessionHistory = showSessionHistory,
                                                            currentRoom = currentRoom,
                                                            directoryVerified = profiles.directoryVerified,
                                                            defaultProfile = botDirectory?.defaultProfile,
                                                            groups = groups,
                                                            session = session,
                                                            minimal = minimal,
                                                            onDeviceEngine = api.phone != null,
                                                            availableHeight = chatHeight,
                                                            canDisplayProfile = access::canDisplayProfile,
                                                            canChat = access::canChat,
                                                        ),
                                                    history =
                                                        ChatHistoryPaging(
                                                            loadScope = state.appScope,
                                                            loadPage = { sid, offset ->
                                                                historyLoader.loadHistoryPage(
                                                                    profileSessionKey(session.botProfile, sid),
                                                                    offset,
                                                                    pagination = session,
                                                                )
                                                            },
                                                            onRetryHistory =
                                                                buildRetryHistoryAction(
                                                                    taskAccess = taskAccess,
                                                                    session = session,
                                                                    onRetryHistory = coldStartRestore::retryHistory,
                                                                ),
                                                            cachedMatch =
                                                                searchState.resolveCachedMatchForSession(
                                                                    session,
                                                                    access::canListSessions,
                                                                ),
                                                            sourceToReveal =
                                                                inboxState.requestedLocation?.takeIf {
                                                                    it.sessionKey == session.key
                                                                },
                                                            onSourceRevealed = { inboxState.clearLocation(it) },
                                                            promptToReveal =
                                                                inboxState.requestedPrompt?.takeIf {
                                                                    it.sessionKey == session.key
                                                                },
                                                            onPromptRevealed = { inboxState.clearPrompt() },
                                                            readState =
                                                                readStateForActiveChat(
                                                                    markers = markers,
                                                                    mayRead = mayRead,
                                                                    state = state,
                                                                    uiAuth = uiAuth,
                                                                    navigation = navigation,
                                                                    session = session,
                                                                ),
                                                            unreadResults =
                                                                unreadResultsForSession(
                                                                    sessionKeys = sessionKeys,
                                                                    entries = resultAccess.resultEntries,
                                                                ),
                                                            resultInbox = resultInbox.takeIf { mayRead && currentRoom == null },
                                                            onConversationDisplayed = onConversationDisplayed,
                                                            displayChoice = displaySettings.choice,
                                                            messageAttachments = { msg -> sprint.messageAttachmentsFor(session, msg) },
                                                        ),
                                                    turns =
                                                        ChatTurnActions(
                                                            onSend = sendFromComposer,
                                                            onStop = { turnCommands.stop(session, it) },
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
                                                            onReviewRunning =
                                                                buildChatTurnReviewAction(
                                                                    session = session,
                                                                    taskAccess = taskAccess,
                                                                    onInspectInterrupted = { s, turn, manual ->
                                                                        turnCommands.inspectInterrupted(s, turn, manual = manual)
                                                                    },
                                                                    onRetryHistory = coldStartRestore::retryHistory,
                                                                ),
                                                            onTakeOver =
                                                                buildChatTurnTakeoverAction(
                                                                    session = session,
                                                                    state = state,
                                                                    taskAccess = taskAccess,
                                                                    sprint = sprint,
                                                                    canChat = access::canChat,
                                                                    isSessionDenied = access::isSessionDenied,
                                                                    onObserveDirectorySession = turnCommands::observeDirectorySession,
                                                                    onConnectNative = { s, t, allow ->
                                                                        turnCommands.connectNative(
                                                                            s,
                                                                            t,
                                                                            retrySubmission = false,
                                                                            allowTakeover = allow,
                                                                        )
                                                                    },
                                                                ),
                                                            onRefreshUnavailableRoute = unavailableRouteRefresh,
                                                            onSettled = { turnCommands.commitTurn(session, it) },
                                                            onTogglePart = { row, index ->
                                                                turnCommands.toggleTimelinePart(session, row, index)
                                                            },
                                                            onApproval = { turn, part, choice ->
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
                                                            onClarify = { turn, part, skip ->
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
                                                            runningInput = botPreferences.runningInput(),
                                                            allowSessionApproval = isPrivateAuthority && session.hostedRoomKey == null,
                                                            verifiedLiveReply =
                                                                buildVerifiedLiveReplyAction(
                                                                    session = session,
                                                                    taskAccess = taskAccess,
                                                                    libraryIndex = wave2.libraryIndex,
                                                                    artifactReconciler = artifactReconciler,
                                                                ),
                                                            onVerifyLiveReply =
                                                                buildOnVerifyLiveReplyAction(
                                                                    session = session,
                                                                    state = state,
                                                                    api = api,
                                                                    taskAccess = taskAccess,
                                                                    parity = parity,
                                                                    wave2 = wave2,
                                                                    artifactReconciler = artifactReconciler,
                                                                    isSessionDenied = access::isSessionDenied,
                                                                    crossesForkBoundary = historyLoader::crossesForkBoundary,
                                                                    onRequestSessionHistory = { s, force ->
                                                                        historyLoader.requestSessionHistory(s, force = force)
                                                                    },
                                                                ),
                                                            recoveryActions =
                                                                chatRecoveryActionsOrNull(
                                                                    recovery = recovery,
                                                                    currentRoom = currentRoom,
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
                                                                    canChat = access::canChat,
                                                                    canEditTarget = access::canEditTarget,
                                                                    onRetryHistory = { coldStartRestore.retryHistory(session) },
                                                                    onRetryLast = { turnCommands.retryLast(session) },
                                                                    onChangedDirectory = { directoryPolling.changed(it) },
                                                                    onSwitchServer = onSwitchServer,
                                                                    onOpenBotDraft = { target, auth -> openBotDraft(target, auth) },
                                                                ),
                                                        ),
                                                    composer =
                                                        ChatComposerSlice(
                                                            queue = session.queue,
                                                            queueActions =
                                                                rememberComposerQueueActions(
                                                                    state = state,
                                                                    session = session,
                                                                    historyLoader = historyLoader,
                                                                    allowSend = { access.canChat(session.botProfile) },
                                                                    onResumeComposer = { head -> resumeComposerQueue(session, head) },
                                                                ),
                                                            attachmentIntake = attachmentIntake,
                                                            onSendDroppedPhoto = turnCommands::sendDroppedPhoto,
                                                            onQuote = { quote ->
                                                                state.current === session &&
                                                                    access.canEditTarget(session) &&
                                                                    session.appendToDraft(quote)
                                                            },
                                                            references =
                                                                referenceControls.takeIf {
                                                                    currentRoom == null && showVerifiedHistory && toolsEditable
                                                                },
                                                            onInsertInquiry = { request ->
                                                                forkCoordinator.insertConfirmedInquiry(request, uiAuth)
                                                            },
                                                            nativeActions =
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
                                                                    lifecycle::handle401,
                                                                    features = { wave2.hermesFeatures(api) },
                                                                    canReview = {
                                                                        SLASH_MEDIA_CAPABILITY in
                                                                            activeChatRuntimeSummary?.capabilities.orEmpty()
                                                                    },
                                                                    refreshHistory = {
                                                                        historyLoader.requestSessionHistory(session, force = true)
                                                                    },
                                                                    follow = {
                                                                        historyLoader.requestSessionHistory(session, force = true)
                                                                        turnCommands.observeDirectorySession(session)
                                                                    },
                                                                    current = {
                                                                        isNativeComposerTargetCurrent(
                                                                            state,
                                                                            session,
                                                                            access::isSessionDenied,
                                                                        ) &&
                                                                            access.canChat(activeChatProfile) &&
                                                                            access.canEditTarget(session) &&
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
                                                                    enabled =
                                                                        isPrivateAuthority &&
                                                                            !minimal &&
                                                                            !session.sessionId.isNullOrBlank(),
                                                                    guardTargetDenied = access::isSessionDenied,
                                                                ),
                                                            features = wave2.hermesFeaturesForAuthority(api, isPrivateAuthority),
                                                            mentionCandidates = mentionCandidates,
                                                            onComposerFocusChanged = wave2::onComposerFocusChanged,
                                                            keyboardOwnerCurrent = {
                                                                state.logged &&
                                                                    state.authGeneration == uiAuth &&
                                                                    state.current === session &&
                                                                    navigation.page == HomePage.Chat &&
                                                                    workspace == null &&
                                                                    access.canEditTarget(session)
                                                            },
                                                            keyboardSubmissionAllowed = {
                                                                homeNav.chatOwnsKeyboard(uiAuth, session, ::hasPendingReview) &&
                                                                    access.canEditTarget(session) &&
                                                                    access.canChat(session.botProfile) &&
                                                                    taskAccess.resolve(keyboardOwner, sameTurn = true) === session &&
                                                                    !session.stale &&
                                                                    currentRoom?.let(groups::canReadRoom) != false
                                                            },
                                                            onRewriteAsNew =
                                                                buildChatRewriteAsNewAction(
                                                                    mayRead = mayRead,
                                                                    toolsEditable = toolsEditable,
                                                                    session = session,
                                                                    state = state,
                                                                    uiAuth = uiAuth,
                                                                    currentRoom = currentRoom,
                                                                    groups = groups,
                                                                    activeChatProfile = activeChatProfile,
                                                                    chatContracts = chatContracts,
                                                                    scope = scope,
                                                                    roomSlot = access::roomSlot,
                                                                    canChat = access::canChat,
                                                                    onSendGroup = { target, text, finishEdit ->
                                                                        sendGroup(
                                                                            target,
                                                                            text,
                                                                            emptyList(),
                                                                            consumeDraft = false,
                                                                            finishEdit = finishEdit,
                                                                        )
                                                                    },
                                                                    onStartRewritten = { target, text, key, rewrittenReply ->
                                                                        turnCommands.startNative(
                                                                            target,
                                                                            text,
                                                                            key,
                                                                            attachments = emptyList(),
                                                                            consumeDraft = false,
                                                                            rewrittenReply = rewrittenReply,
                                                                        )
                                                                    },
                                                                ),
                                                        ),
                                                    modifier = weighted,
                                                    choices =
                                                        ChoiceCardActions(
                                                            cardPhaseFor = { cardKey -> turnCommands.choicePhaseFor(session, cardKey) },
                                                            onChooseOption = { cardKey, card, option, onSettled ->
                                                                turnCommands.chooseCardOptionIfCurrent(
                                                                    s = session,
                                                                    cardKey = cardKey,
                                                                    card = card,
                                                                    option = option,
                                                                    isCurrent = {
                                                                        state.logged &&
                                                                            state.authGeneration == uiAuth &&
                                                                            state.current === session &&
                                                                            currentRoom == null &&
                                                                            !access.isSessionDenied(session)
                                                                    },
                                                                    onSettled = onSettled,
                                                                )
                                                            },
                                                        ),
                                                    voice =
                                                        VoiceDictationSlice(
                                                            voiceAction = startVoiceForCurrentSession,
                                                            voiceState = wave2.voiceState,
                                                            onCancelVoiceRecording = wave2::cancelVoiceRecording,
                                                            onFinishVoiceRecording = wave2::finishVoiceRecording,
                                                            onRetryVoiceTranscribe = wave2::retryVoiceTranscribe,
                                                            onDiscardVoiceFailed = wave2::discardVoiceFailed,
                                                        ),
                                                    slash =
                                                        ChatSlashSlice(
                                                            slashCapabilities = chatSlashCaps,
                                                            commandAllowed = {
                                                                isSlashCommandAllowed(
                                                                    minimal = minimal,
                                                                    chatOwnsKeyboard =
                                                                        homeNav.chatOwnsKeyboard(uiAuth, session, ::hasPendingReview),
                                                                    canEditTarget = access.canEditTarget(session),
                                                                    currentRoom = currentRoom,
                                                                    showVerifiedHistory = showVerifiedHistory,
                                                                    showSessionHistory = showSessionHistory,
                                                                    canChat = access.canChat(session.botProfile),
                                                                    isImporting = attachmentIntake.isImporting(session),
                                                                    taskAccess = taskAccess,
                                                                    commandRoute = commandRoute,
                                                                    reviewedTask = reviewedTask,
                                                                    session = session,
                                                                )
                                                            },
                                                            onSlashCommand = { request ->
                                                                dispatchChatSlashCommand(
                                                                    request = request,
                                                                    session = session,
                                                                    minimal = minimal,
                                                                    parity = parity,
                                                                    taskAccess = taskAccess,
                                                                    reviewedTask = reviewedTask,
                                                                    topBarActions = topBarActions,
                                                                    sidePanel = sidePanel,
                                                                    transcriptTools = transcriptTools,
                                                                    chooseCommandStop = chooseCommandStop,
                                                                    reviewSessionControl = reviewSessionControl,
                                                                    chatOwnsKeyboard = {
                                                                        homeNav.chatOwnsKeyboard(uiAuth, session, ::hasPendingReview)
                                                                    },
                                                                    canEditTarget = access::canEditTarget,
                                                                    isImporting = attachmentIntake::isImporting,
                                                                    onNewChat = ::newChat,
                                                                )
                                                            },
                                                            onConfirmWorkflowTurn =
                                                                buildConfirmWorkflowTurnAction(
                                                                    isPrivateAuthority = isPrivateAuthority,
                                                                    session = session,
                                                                    state = state,
                                                                    uiAuth = uiAuth,
                                                                    activeChatProfile = activeChatProfile,
                                                                    isSessionDenied = access::isSessionDenied,
                                                                    crossesForkBoundary = historyLoader::crossesForkBoundary,
                                                                    onStartNative = { s, prompt, id, display ->
                                                                        turnCommands.startNative(
                                                                            s,
                                                                            prompt,
                                                                            id,
                                                                            attachments = emptyList(),
                                                                            consumeDraft = false,
                                                                            displayText = display,
                                                                        )
                                                                    },
                                                                ),
                                                            onLoadHandoff =
                                                                buildLoadHandoffAction(
                                                                    handoffProfile = handoffProfile,
                                                                    wave2 = wave2,
                                                                    session = session,
                                                                    uiAuth = uiAuth,
                                                                    handle401 = lifecycle::handle401,
                                                                ),
                                                            handoffBusy = wave2.handoffBusyBySession[session.key] == true,
                                                            handoffError = wave2.handoffErrorBySession[session.key],
                                                            onConfirmHandoff =
                                                                buildConfirmHandoffAction(
                                                                    handoffProfile = handoffProfile,
                                                                    wave2 = wave2,
                                                                    session = session,
                                                                    uiAuth = uiAuth,
                                                                    handle401 = lifecycle::handle401,
                                                                ),
                                                        ),
                                                    rewind =
                                                        ChatRewindSlice(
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
                                                            pendingRewindRecovery = pendingRewrite,
                                                            onRestorePendingRewind = rewindActions.onRestorePendingRewind,
                                                            onCheckPendingRewindProgress = rewindActions.onCheckPendingRewindProgress,
                                                            onBringBackPendingRewindDraft = rewindActions.onBringBackPendingRewindDraft,
                                                            onDismissPendingRewind = rewindActions.onDismissPendingRewind,
                                                        ),
                                                    group =
                                                        ChatGroupSlice(
                                                            locationSharingRoom = currentRoom,
                                                            groupHistory =
                                                                currentRoom?.takeIf { transcriptAvailable }?.let(
                                                                    groups::history,
                                                                ),
                                                            groupTimeline =
                                                                buildGroupTimelineSlot(
                                                                    currentRoom = currentRoom,
                                                                    p = p,
                                                                    groups = groups,
                                                                    workgroupStore = workgroupStore,
                                                                    markers = markers,
                                                                    mayRead = mayRead,
                                                                    minimal = minimal,
                                                                    sharing = sharing,
                                                                    state = state,
                                                                    session = session,
                                                                    accountLibrary = accountLibrary,
                                                                    inboxState = inboxState,
                                                                    profiles = profiles,
                                                                    uiAuth = uiAuth,
                                                                    canDisplayProfile = access::canDisplayProfile,
                                                                    canEditTarget = access::canEditTarget,
                                                                    openGroup = ::openGroup,
                                                                    openMemberApproval = ::openMemberApproval,
                                                                    sendGroup = { s, text, files, consume ->
                                                                        sendGroup(s, text, files, consume)
                                                                    },
                                                                    showMeeting = ::showMeeting,
                                                                    handle401 = lifecycle::handle401,
                                                                ),
                                                            onRevealGroupEvent = { eventId ->
                                                                currentRoom?.let {
                                                                    inboxState.requestGroupEvent(
                                                                        GroupEventLocation(it.key, eventId),
                                                                    )
                                                                }
                                                            },
                                                            onWorkgroupProposal =
                                                                buildPrivateWorkgroupProposalAction(
                                                                    currentRoom = currentRoom,
                                                                    session = session,
                                                                    primaryBot = primaryBot,
                                                                    workgroupStore = workgroupStore,
                                                                    attachmentStore = attachmentStore,
                                                                    showMeeting = ::showMeeting,
                                                                ),
                                                        ),
                                                    transcript =
                                                        ChatTranscriptToolsSlice(
                                                            transcriptRequest = transcriptTools.request,
                                                            sharing = sharing,
                                                            onCloseTranscriptTool = transcriptTools::close,
                                                            timelineRemoteEntries = timelineReading.index?.entries.orEmpty(),
                                                            timelineBookmarkedIds = timelineReading.bookmarks,
                                                            questionsOnlyReadingMode = timelineReading.navigator.questionsOnlyReadingMode,
                                                            onExitQuestionsOnly = {
                                                                timelineReading.navigator.questionsOnlyReadingMode = false
                                                            },
                                                            onOpenTimelineSheet = {
                                                                parity.commandPaletteController.open(
                                                                    initialQuestionFilter = TopSearchQuestionFilter.QuestionsOnly,
                                                                )
                                                            },
                                                            onTimelineJumpToNode = { node ->
                                                                revealQuestion(timelineReading.locate(node))
                                                            },
                                                            onReplyJump = { location ->
                                                                handleChatReplyJump(
                                                                    location = location,
                                                                    state = state,
                                                                    session = session,
                                                                    currentRoom = currentRoom,
                                                                    showVerifiedHistory = showVerifiedHistory,
                                                                    showSessionHistory = showSessionHistory,
                                                                    isSessionDenied = access::isSessionDenied,
                                                                    timelineReading = timelineReading,
                                                                    inboxState = inboxState,
                                                                )
                                                            },
                                                        ),
                                                    branching =
                                                        buildChatBranchSlice(
                                                            forkAction = forkAction,
                                                            forkCoordinator = forkCoordinator,
                                                            forkContext = forkContext,
                                                            authoritativeHistoryCurrent = authoritativeHistoryCurrent,
                                                            parity = parity,
                                                        ),
                                                    controls =
                                                        ChatStatusAndControlsSlice(
                                                            sidePanel = sidePanel,
                                                            contextSummary = activeContextSummary,
                                                            onOpenContextUsage = openContextUsage,
                                                            sessionChoices = sessionChoices,
                                                            onOpenModelParameters = openModelParameters,
                                                            statusBarConfig = parity.activeChatStatusBarConfig,
                                                            liveMetrics = activeChatLiveMetrics,
                                                            onOpenAnalytics = { parity.openRoute(ParityRoute.Analytics) },
                                                            compactingContext = sprint.compactingSessionKey == session.key,
                                                        ),
                                                    liveTasks =
                                                        rememberChatInlineTasksSlice(
                                                            session = session,
                                                            currentRoom = currentRoom,
                                                            activeChatProfile = activeChatProfile,
                                                            isPrivateAuthority = isPrivateAuthority,
                                                            state = state,
                                                            sprint = sprint,
                                                            wave2 = wave2,
                                                            taskAccess = taskAccess,
                                                            uiAuth = uiAuth,
                                                            canChangeTab = homeNav::canChangeTab,
                                                            canDisplayProfile = access::canDisplayProfile,
                                                            openBotDraft = { target, auth -> sessionNavigation.openBotDraft(target, auth) },
                                                            handle401 = lifecycle::handle401,
                                                        ),
                                                    reactions =
                                                        buildChatReactionsSlice(
                                                            wave2 = wave2,
                                                            session = session,
                                                            activeChatProfile = activeChatProfile,
                                                            isPrivateAuthority = isPrivateAuthority,
                                                            state = state,
                                                            taskAccess = taskAccess,
                                                            uiAuth = uiAuth,
                                                            handle401 = lifecycle::handle401,
                                                        ),
                                                    queueControls =
                                                        ChatQueueControlsSlice(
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
                                                        ),
                                                    accounts =
                                                        ChatSurfaceAccountsSlice(
                                                            toolAccount =
                                                                dashboardAccount.takeIf {
                                                                    state.logged &&
                                                                        uiAuth == state.authGeneration &&
                                                                        showVerifiedHistory &&
                                                                        currentRoom == null &&
                                                                        session.hostedRoomKey == null &&
                                                                        !access.isSessionDenied(session)
                                                                },
                                                            phoneAssistAccount =
                                                                dashboardAccount.takeIf {
                                                                    mayRead &&
                                                                        currentRoom == null &&
                                                                        access.canChat(session.botProfile) &&
                                                                        state.current === session
                                                                },
                                                            libraryActions = libraryActions,
                                                            linkPreviews = linkPreviews,
                                                        ),
                                                )
                                            }
                                        }
                                        RootChatModelConfirmationHost(
                                            activeChatProfile = activeChatProfile,
                                            choices = choices,
                                            session = session,
                                            sprint = sprint,
                                            uiAuth = uiAuth,
                                            handle401 = lifecycle::handle401,
                                        )
                                        RootContextUsageDialogHost(sprint, session, activeContextSummary, minimal)
                                    }
                                    RootTopSearchDropdownHost(
                                        controller = parity.commandPaletteController,
                                        searchState = searchState,
                                        searchHost = searchHost,
                                        navigation = navigation,
                                        state = state,
                                        session = session,
                                        profiles = profiles,
                                        taskAccess = taskAccess,
                                        minimal = minimal,
                                        scheduleNavigation = scheduleNavigation,
                                        scope = scope,
                                        drawer = drawer,
                                        timelineReading = timelineReading,
                                        revealQuestion = ::revealQuestion,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            ArchiveUndoBar(
                archives,
                feedController.shelves,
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
            canEditTarget = access::canEditTarget,
            roomSlot = access::roomSlot,
            isSessionDenied = access::isSessionDenied,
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
            sessionOpener = sessionNavigation,
            revealDestinationChat = ::revealDestinationChat,
            onUnauthorized = lifecycle::handle401,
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
            currentRoomSlot = { access.roomSlot(state.current) },
            canDisplayProfile = access::canDisplayProfile,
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
            canDisplayProfile = access::canDisplayProfile,
            openMemberApproval = ::openMemberApproval,
            onNewChat = ::newChat,
            onUnauthorized = lifecycle::handle401,
        )
        DetachedSearchMatchOverlay(
            match = searchState.detachedSearchMatch,
            currentMatch = { searchState.detachedSearchMatch },
            canDisplayProfile = access::canDisplayProfile,
            canListSessions = access::canListSessions,
            currentSearchInvalidationEpoch = searchState::currentSearchInvalidationEpoch,
            onDismissIfCurrent = searchState::dismissDetachedIfCurrent,
        )
        RootWorkspaceLayerHost(
            navigation = navigation,
            scheduleNavigation = scheduleNavigation,
            directoryLocals =
                WorkspaceDirectoryLocals(
                    forkChildKeys = access.currentForkChildKeys(forkLinks),
                    webPreviewHost = parity.webPreviewHost,
                    subagentControlClient = subagentControlClient,
                    approvalJobSelections = approvalJobSelections,
                ),
            settingsLocals =
                WorkspaceSettingsLocals(
                    capabilityClient = parity.capabilityClient,
                    memoryClient = parity.memoryClient,
                    agentDistributionClient = agentDistributionClient,
                    botProfileClient = botProfileClient,
                    agentActions = resultCoordinator.agentActions,
                ),
            canDisplayProfile = access::canDisplayProfile,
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
                    onLeaveWorkspace = lifecycle::leaveWorkspace,
                    onSwitchServer = onSwitchServer,
                    onClaimLegacy = onClaimLegacy,
                    onSignOut = lifecycle::endSession,
                    botCreator = botCreator,
                    chatConnections = chatConnections,
                    chatContracts = chatContracts,
                    capabilitySnapshots = capabilitySnapshots,
                    networkRevision = networkRevision,
                    creationModels = lifecycle::creationModels,
                    refreshCapabilities = { target, details, manual, skillsChanged ->
                        directoryOwner.refreshCapabilities(target, details, manual, skillsChanged)
                    },
                    onUnauthorized = lifecycle::handle401,
                    settingsHomeScroll = settingsHomeScroll,
                    primaryBot = primaryBot,
                    accountInfo = connectionState.accountInfo,
                    minimal = minimal,
                    usageMode = usageMode,
                    onChangeMode = { homeNav.changeMode(it) },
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
                    scheduledDrafts = scheduledDrafts,
                    openScheduledInquiry = forkCoordinator::openScheduledInquiry,
                    onUnauthorized = lifecycle::handle401,
                    groups = groups,
                    canDisplayProfile = access::canDisplayProfile,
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
                    onUnauthorized = lifecycle::handle401,
                )
            },
            logged = state.logged,
        )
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
            accountLibrary = accountLibrary,
            showFirstQuestion = firstQuestionUi.showPicker(),
            firstQuestionHost = firstQuestionHost,
            currentRoom = currentRoom,
            isSameDashboardAccount = {
                dashboardAccount == null || activity.dashboard.account === dashboardAccount
            },
            canReadAssistPage = {
                dashboardAccount == null ||
                    (activity.dashboard.account === dashboardAccount && PhoneAssist.policy(activity).canRead)
            },
            shareAccountLabel = firstQuestionUi::shareAccountLabel,
            canEditTarget = access::canEditTarget,
            canListSessions = access::canListSessions,
            isSessionDenied = access::isSessionDenied,
            roomSlot = access::roomSlot,
            privateDraftRecipient = resultCoordinator::privateDraftRecipient,
            nextRoute = access::nextRoute,
            setNextProfile = {},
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
                canListSessions = access::canListSessions,
                canEditTarget = access::canEditTarget,
                isSessionDenied = access::isSessionDenied,
                privateDraftRecipient = resultCoordinator::privateDraftRecipient,
                localSnapshot = ::localSnapshot,
                setNextProfile = {},
                revealDestinationChat = ::revealDestinationChat,
                minimal = minimal,
                searchState = searchState,
            )

        RootUpdateSheetOverlay(updatePanel)
        val parityContext =
            rememberParitySessionContext(
                state = state,
                api = api,
                accountKey = accountKey,
                dashboardAccount = dashboardAccount,
                primaryBot = primaryBot,
                verifiedRoutes = verifiedRoutes,
                profiles = profiles,
                groups = groups,
                sprint = sprint,
                taskAccess = taskAccess,
                canDisplayProfile = access::canDisplayProfile,
                isSessionDenied = access::isSessionDenied,
            )
        val parityBot = parityContext.parityBot
        val parityBotLabel = parityContext.parityBotLabel
        val parityAuthBots = parityContext.parityAuthBots
        val parityWorkgroups = parityContext.parityWorkgroups
        val parityCurrentModel = parityContext.parityCurrentModel
        val localAgentProgressRuns = parityContext.localAgentProgressRuns
        val activeAccountIdentity = parityContext.activeAccountIdentity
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

        fun pageOwner(profile: String): TaskOwner? =
            resolveParityPageOwner(
                profile = profile,
                api = api,
                uiAuth = state.authGeneration,
                taskAccess = taskAccess,
                profiles = profiles,
                sprint = sprint,
            )

        fun pendingRoster() = profiles.directory == null && !profiles.directoryDenied && !profiles.loginExpired && taskAccess.active
        val stopParityTurn: (TaskLocation) -> TaskReceipt = { location ->
            stopParityTurn(location, taskAccess, turnCommands::stop)
        }
        val openHistorySearchFromPalette: (String) -> Boolean = { query ->
            searchState.openHistorySearchFromChrome(
                query = query,
                sessionQuery = searchHost.sessionQuery,
                navigation = navigation,
                current = state.current,
                taskAccess = taskAccess,
                minimal = minimal,
                scheduleNavigation = scheduleNavigation,
                scope = scope,
                drawer = drawer,
            )
        }
        val openParitySession: (String, String) -> Unit = { prof, sid ->
            openParityVerifiedSession(
                profile = prof,
                sessionId = sid,
                taskAccess = taskAccess,
                sessionOpener = sessionNavigation,
                isSessionDenied = access::isSessionDenied,
                onHint = { state.hint = it },
            )
        }
        val handleParityTaskAction: (CommandCenterAction) -> Unit = { action ->
            handleParityCommandCenterAction(
                action = action,
                taskAccess = taskAccess,
                scheduleNavigation = scheduleNavigation,
                sprint = sprint,
                parity = parity,
                resultAccess = resultAccess,
                resultCoordinator = resultCoordinator,
                sessionNavigation = sessionNavigation,
                localSnapshot = ::localSnapshot,
                openLocalEntry = ::openLocalEntry,
                isSessionDenied = access::isSessionDenied,
                onHint = { state.hint = it },
            )
        }
        val addPreparedParityText: (SessionState, String) -> Boolean = { target, text ->
            navigation.appendPreparedDraft(target, state.current, text, access::canEditTarget, ::revealDestinationChat)
        }
        ParityPlatformEffectsHost(
            parity = parity,
            api = api,
            accountKey = accountKey,
            activeAccountIdentity = activeAccountIdentity,
            activeProfile = parityBot,
            activeProfileLabel = parityBotLabel,
            authorizedBots = parityAuthBots,
            isDirectoryDenied = sprint::isDirectoryDenied,
            session = state.current,
            taskAccess = taskAccess,
            taskTools = subagentControlClient,
            sprint = sprint,
            commandCenterSnapshot = resultAccess.taskSnapshot,
            localAgentRuns = localAgentProgressRuns,
            webDraft = webDraft,
            onStopTurn = stopParityTurn,
            onRunScheduled = { ticket, task ->
                runScheduledParityRecovery(
                    ticket = ticket,
                    task = task,
                    scheduler = parity.errorRecoveryController.scheduler,
                    taskAccess = taskAccess,
                    botPreferences = botPreferences,
                    connectNative = { target, turn, onOutcome, epoch, retryTicket, allowRetry ->
                        turnCommands.connectNative(
                            target,
                            turn,
                            retrySubmission = false,
                            onAdmissionOutcome = onOutcome,
                            expectedSessionEpoch = epoch,
                            retryTicket = retryTicket,
                            allowRetry = allowRetry,
                        )
                    },
                )
            },
        )
        ParityCommandPaletteOwner(
            parity = parity,
            scopeState =
                ParityPaletteScope(
                    api = api,
                    accountKey = accountKey,
                    activeProfile = parityBot,
                    activeProfileLabel = parityBotLabel,
                    session = state.current,
                    uiAuth = state.authGeneration,
                    online = profiles.directoryVerified,
                    taskAccess = taskAccess,
                    pageOwner = ::pageOwner,
                    pendingRoster = ::pendingRoster,
                ),
            sources =
                ParityPaletteSources(
                    profiles = profiles,
                    sprint = sprint,
                    workspaces = workspaces,
                    authorizedBots = parityAuthBots,
                    directorySessions = state.directory.sessions(),
                    workgroupRooms = parityWorkgroups,
                    projects = searchState.projectCatalog?.entries.orEmpty(),
                    capabilitySnapshots = capabilitySnapshots,
                    libraryArtifacts = accountLibrary.visible,
                    commandCenterSnapshot = resultAccess.taskSnapshot,
                    currentModelLabel = parityCurrentModel,
                ),
            actions =
                ParityPaletteActions(
                    onRefreshPalette = { profile, includeProjects ->
                        refreshParityPalette(
                            profile = profile,
                            includeProjects = includeProjects,
                            searchState = searchState,
                            refreshCapabilities = { p, details, manual, includeMemory ->
                                directoryOwner.refreshCapabilities(p, details, manual, includeMemory = includeMemory)
                            },
                        )
                    },
                    onSearchHistory = openHistorySearchFromPalette,
                    onOpenManagementPage = { page, owner ->
                        openParityManagementPage(navigation, page, owner, parityBot)
                    },
                    onOpenPaletteRecord = paletteRouter::openPaletteRecord,
                    onPaletteDraft = { actor, selectBot ->
                        handlePaletteDraftAction(
                            actor = actor,
                            selectBot = selectBot,
                            taskAccess = taskAccess,
                            scheduleNavigation = scheduleNavigation,
                            privateDraftRecipient = resultCoordinator::privateDraftRecipient,
                            state = state,
                            persistence = persistence,
                            canChat = access::canChat,
                            openBotDraft = { target, auth -> openBotDraft(target, auth) },
                            revealDestinationChat = ::revealDestinationChat,
                        )
                    },
                    onInsertQuickCommand = { location, command ->
                        insertPaletteQuickCommand(
                            location = location,
                            command = command,
                            taskAccess = taskAccess,
                            parity = parity,
                            state = state,
                            navigation = navigation,
                            scheduleNavigation = scheduleNavigation,
                            canEditTarget = access::canEditTarget,
                            revealDestinationChat = ::revealDestinationChat,
                        )
                    },
                    onTaskAction = handleParityTaskAction,
                    onStopTurn = stopParityTurn,
                    onExportSession = {
                        transcriptTools.exportFromPalette(
                            isCurrentSession = state.current === session,
                            canReadSource = currentRoom?.let { groups.canReadRoom(it) } ?: timelineReading.current(),
                            onReveal = ::revealDestinationChat,
                            onReject = parity.commandPaletteController::reject,
                        )
                    },
                    onReconnectServer = {
                        coldStartRestore.retryHistory(state.current)
                        directoryPolling.changed(parityBot)
                    },
                    onCheckUpdates = { checkUpdatesFromPalette(activity, updatePanel) },
                    onOpenScheduledTasks = { prof ->
                        openPaletteScheduledTasks(prof, primaryBot, taskAccess, navigation) { state.hint = it }
                    },
                    onOpenLibrary = { prof ->
                        openPaletteLibrary(prof, primaryBot, taskAccess, navigation) { state.hint = it }
                    },
                    onUnauthorized = lifecycle::handle401,
                ),
            timelineReading = timelineReading,
            onJumpToTimelineRow = ::revealQuestion,
            suppressOverlay = (navigation.page == HomePage.Chat && workspace == null),
        )
        parity.activeChatOverlay?.let { overlay ->
            ParityChatOverlayHost(
                overlay = overlay,
                taskAccess = taskAccess,
                libraryIndex = wave2.libraryIndex,
                parity = parity,
                api = api,
                accountKey = accountKey,
                activeProfile = parityBot,
                agentActions = resultCoordinator.agentActions,
                session = state.current,
                inputHistory = access.inputHistoryFor(state.current),
                addPreparedText = addPreparedParityText,
                sprint = sprint,
                directorySessions = state.directory.sessions(),
                batchAccess = batchAccess,
                uiAuth = state.authGeneration,
                timelineReading = timelineReading,
                onJumpToTimelineRow = ::revealQuestion,
                onSearchInConversation = { query ->
                    transcriptTools.openSearchQueryIfCurrent(query, timelineReading)
                },
                onExecuteBranchFromMessage = forkCoordinator::startFork,
                onPaste = { target -> attachmentIntake.pasteClipboard(ctx, target) },
                queueScreen = { dismiss ->
                    QueueWorkspace(
                        api = api,
                        access = taskAccess,
                        session = state.current,
                        sprint = sprint,
                        prefs = prefs,
                        contract = chatContracts[parityBot],
                        onUnauthorized = lifecycle::handle401,
                        dismiss = dismiss,
                        onAction = { request ->
                            request.dispatch(
                                state = state,
                                access = taskAccess,
                                sprint = sprint,
                                finish = turnCommands::commitTurn,
                                start = { target, item, selected, onResult ->
                                    turnCommands.dispatchQueued(
                                        s = target,
                                        item = item,
                                        singleEntry = selected,
                                        onAdmissionOutcome = onResult,
                                    )
                                },
                            )
                        },
                    )
                },
                interjectionScreen = { request, dismiss ->
                    TaskInterjectionHost(
                        request,
                        taskAccess,
                        state,
                        writable = { target ->
                            access.canChat(target.botProfile) &&
                                access.canEditTarget(target) &&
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
                onOpenSession = openParitySession,
                onDismiss = { parity.dismissChatOverlay(overlay) },
            )
        }
        ParityRouteOverlayHost(
            parity = parity,
            env =
                ParityRouteEnvironment(
                    api = api,
                    accountKey = accountKey,
                    dashboardAccount = dashboardAccount,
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
                    avatars = profiles.avatars,
                ),
            callbacks =
                ParityRouteCallbacks(
                    onRefreshCapabilities = { profile ->
                        directoryOwner.refreshCapabilities(profile, includeDetails = true, manual = true, includeMemory = false)
                    },
                    onOpenManagementPage = { page, owner ->
                        openParityManagementPage(navigation, page, owner, parityBot)
                    },
                    onUseExample = { destination, text ->
                        useOnboardingExampleDraft(
                            destination = destination,
                            text = text,
                            state = state,
                            parity = parity,
                            profiles = profiles,
                            scheduleNavigation = scheduleNavigation,
                            canEditTarget = access::canEditTarget,
                            crossesForkBoundary = access::crossesForkBoundary,
                            revealDestinationChat = ::revealDestinationChat,
                        )
                    },
                    onOpenSession = openParitySession,
                    onTaskAction = handleParityTaskAction,
                    onContinueRoutineInChat = sessionNavigation::continueRoutineInChat,
                    onSwitchServer = { lifecycle.leaveWorkspace(onSwitchServer) },
                    onSignOut = { lifecycle.endSession(state.authGeneration, null) },
                    onUnauthorized = lifecycle::handle401,
                    canChangeTab = homeNav::canChangeTab,
                    onNavigate = homeNav::navigateTab,
                    onSelectBot = { target -> openBotDraft(target, state.authGeneration) },
                    addKanbanQuote = homeNav::addKanbanQuote,
                    addPreparedText = addPreparedParityText,
                ),
            activeProfile = parityBot,
            authorizedBots = parityAuthBots,
            session = state.current,
            directorySessions = state.directory.sessions(),
            capabilitySnapshots = capabilitySnapshots,
            commandCenterSnapshot = resultAccess.taskSnapshot,
            taskAccess = taskAccess,
            uiAuth = state.authGeneration,
            online = profiles.directoryVerified,
            pageOwner = ::pageOwner,
            pendingRoster = ::pendingRoster,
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
            canChat = access::canChat,
            canEditTarget = access::canEditTarget,
            isSessionDenied = access::isSessionDenied,
            sessionOpener = sessionNavigation,
            placePrivateDraft = paletteRouter::placePrivateDraft,
            revealDestinationChat = ::revealDestinationChat,
            openBotDraft = ::openBotDraft,
        )
    }
}
