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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWindowAppearance
import app.hermes.android.designsystem.resolveHermesWindowAppearance
import kotlinx.coroutines.CancellationException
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
    SignedInRootEntry(state = state, onLogin = { activity.Login() }) {
        val p = LocalPalette.current
        val ctx = LocalContext.current
        val displaySettings = rememberTranscriptDisplay(prefs)
        val botPreferences = accountPreferences ?: remember(prefs, api, accountKey) { BotProfilePreferences(prefs, accountKey) }
        val usageMode = botPreferences.activeMode
        val minimal = usageMode == UsageMode.Minimal
        val compactChat = !minimal && compactChatWindow()
        val scheduleNavigation = remember(accountKey, state.authGeneration) { ScheduleNavigation() }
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
        val parity = rememberParityRootState(ctx, api, accountKey, navigation)
        val directoryFilters = rememberSessionDirectoryFilterState(state.authGeneration)
        val clearSearchRef = remember { AtomicReference<((Set<String>, Set<String>) -> Unit)?>(null) }
        val accountScope =
            rememberRootAccountScope(
                dashboard = activity.dashboard,
                lifecycleOwner = activity.lifecycle,
                api = api,
                state = state,
                searchDatabaseName = searchDatabaseName,
                prefs = prefs,
                accountKey = accountKey,
                dashboardAccount = dashboardAccount,
                botPreferences = botPreferences,
                recorder = recorder,
                includeExternalChannels = directoryFilters.includeExternalChannels,
                artifactTracker = parity.artifactTracker,
                onRevokeDiscoveries = { profile, sid ->
                    parity.artifactTracker.revoke(api.origin.toString(), profile, sid)
                },
                onClearSearchMatches = { keys, localKeys ->
                    clearSearchRef.get()?.invoke(keys, localKeys)
                },
                onMarkedConversationRead = { parity.onboardingStore.mastered(GuidanceCue.Unread) },
                onOpenServerLogin = { originKey, suggestedProfile ->
                    navigation.workspace =
                        HermesWorkspace.Settings(
                            suggestedProfile,
                            initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
                            serverToLogin = originKey,
                        )
                },
                onSignOut = onSignOut,
                clearAssistDraft = { activity.assistDraft = null },
            )
        val identity = accountScope.identity
        val workspaceHandle = accountScope.workspace
        val directory = accountScope.directory
        val collaboration = accountScope.collaboration
        val scope = identity.scope
        val searchState = rememberRootSearchNavigationState(state, navigation, directory.localSearch)
        DisposableEffect(clearSearchRef, searchState) {
            val callback = searchState::clearSearchMatchesForKeys
            clearSearchRef.set(callback)
            onDispose { clearSearchRef.compareAndSet(callback, null) }
        }
        val groupWorkgroup =
            rememberGroupAndWorkgroupState(
                profiles = workspaceHandle.profiles,
                taskAccess = workspaceHandle.taskAccess,
                authGeneration = state.authGeneration,
            )
        val multiSelectDeleteMode = navigation.settingsOrigin?.selecting == true
        var workspace by navigation::workspace
        val drawer = key(state, state.logged, state.authGeneration) { rememberDrawerState(DrawerValue.Closed) }
        BindMultiSelectDrawerEffect(multiSelectDeleteMode, drawer)

        fun revealDestinationChat() = revealWorkspaceDestinationChat(navigation, searchState, drawer, scope)

        val inboxState = rememberRootResultAndInboxState(state, directory.resultInbox, collaboration.groups, minimal)
        BindResultNotificationIntents(activity, accountKey, state, directory.resultInbox, collaboration.groups, inboxState)
        BindLifecycleInboxClearer(workspaceHandle.lifecycle, inboxState)
        val attachmentIntake =
            rememberComposerAttachmentIntake(
                state,
                collaboration.attachmentStore,
                workspaceHandle.access::canEditTarget,
                roomScope = { target -> workspaceHandle.access.roomSlot(target)?.let(collaboration.groups::attachmentScope) },
                profileAccess = { it.botProfile?.let(api.nativeGateway::phoneProfileAccess) },
            ) { owner, files ->
                workspaceHandle.access.canEditTarget(owner) &&
                    owner.addDraftAttachments(files, collaboration.attachmentStore::hasFile)
            }
        val savedLogins =
            rememberServerLogins(
                activity.dashboard,
                api.origin.toString(),
                state.authGeneration,
                visible = workspace is HermesWorkspace.Settings || groupWorkgroup.showGroupManage,
            )
        val mobileActions =
            rememberRootMobileActionChat(
                identity = identity,
                workspace = workspaceHandle,
                groups = collaboration.groups,
                navigation = navigation,
                parity = parity,
                inboxState = inboxState,
                drawer = drawer,
                revealDestinationChat = ::revealDestinationChat,
            )
        val turnRuntime =
            rememberRootTurnRuntime(
                identity = identity,
                workspace = workspaceHandle,
                directory = directory,
                collaboration = collaboration,
                activity = activity,
                navigation = navigation,
                parity = parity,
                displaySettings = displaySettings,
                mobileActionsProvider = { mobileActions },
                hasPendingGroupEvent = { inboxState.requestedGroupEvent != null },
                onClearSearchMatches = searchState::clearSearchMatchesForKeys,
            )
        val sessionNavigation =
            rememberRootSessionNavigation(
                identity = identity,
                workspace = workspaceHandle,
                directory = directory,
                groups = collaboration.groups,
                navigation = navigation,
                turnCommands = turnRuntime.commands,
                inboxState = inboxState,
                revealDestinationChat = ::revealDestinationChat,
            )
        val meetingController =
            rememberWorkgroupMeetingController(
                groupState = groupWorkgroup,
                identity = identity,
                workspace = workspaceHandle,
                collaboration = collaboration,
                sessionNavigation = sessionNavigation,
                revealDestinationChat = ::revealDestinationChat,
            )

        fun showMeeting(
            origin: WorkgroupOrigin,
            suggested: WorkgroupProposal?,
        ) = meetingController.showMeeting(origin, suggested, workspaceHandle.access.roomSlot(state.current))

        val libraryActions =
            buildRootLibraryActions(
                accountLibrary = collaboration.accountLibrary,
                parity = parity,
                taskAccess = workspaceHandle.taskAccess,
                minimal = minimal,
                openGroup = sessionNavigation::openGroup,
                inboxState = inboxState,
                revealDestinationChat = ::revealDestinationChat,
                sessionNavigation = sessionNavigation,
            )
        val searchHost =
            rememberRootSearchNavigationHost(
                searchState = searchState,
                identity = identity,
                workspace = workspaceHandle,
                directory = directory,
                sessionNavigation = sessionNavigation,
                inboxState = inboxState,
                revealDestinationChat = ::revealDestinationChat,
            )
        val selectedOrigin = activity.dashboard.servers.firstOrNull { it.origin == api.origin }
        accountScope.BindRuntimeObservers(
            lifecycleOwner = activity,
            turnRuntime = turnRuntime,
            selectedOrigin = selectedOrigin,
            inviteGroup = groupWorkgroup.inviteGroup,
            selectedBotFilter = directoryFilters.selectedBotFilter,
            onClearSelectedBotFilter = directoryFilters::clearBotFilter,
            onClearRevokedSearchMatches = {
                searchState.clearRevokedSearchMatches(
                    workspaceHandle.access::canDisplayProfile,
                    workspaceHandle.access::canListSessions,
                )
            },
            onDirectorySession = sessionNavigation::directorySession,
        )

        val session = state.current
        val webDraft = rememberWebDraftDelivery(accountKey, state, session, workspaceHandle.taskAccess, attachmentIntake)
        val historyVisibility =
            computeSessionHistoryVisibility(
                session,
                directory.directoryOwner.historyLoader,
                workspaceHandle.access,
            )
        val showSessionHistory = historyVisibility.showSessionHistory
        val mixedForkHistory = historyVisibility.mixedForkHistory
        val showVerifiedHistory = historyVisibility.showVerifiedHistory
        RootSessionHistorySyncEffects(
            port = accountScope.chatReadingRestore,
            session = session,
            coldStartRestore = turnRuntime.coldStartRestore,
            visibility = historyVisibility,
        )
        val currentRoomSlot = workspaceHandle.access.roomSlot(session)
        val currentRoom = currentRoomSlot?.let(collaboration.groups::roomForDraft)
        val firstQuestionUi =
            evaluateFirstQuestionPlacement(
                sharedContent = sharedContent,
                dashboard = activity.dashboard,
                identity = identity,
                workspace = workspaceHandle,
                groups = collaboration.groups,
                accountInfo = directory.environment.connectionState.accountInfo,
                navigation = navigation,
                session = session,
                currentRoom = currentRoom,
            )
        GroupRoomSheetSyncEffect(
            groupState = groupWorkgroup,
            appState = state,
            currentRoom = currentRoom,
            groups = collaboration.groups,
            canDisplayProfile = workspaceHandle.access::canDisplayProfile,
        )
        val activeChatProfile = session.botProfile ?: workspaceHandle.primaryBot
        val chatConnection = activeChatProfile?.let(directory.environment.chatConnections::get)
        val controlSync =
            rememberRootChatControlSync(
                lifecycle = activity.lifecycle,
                port = accountScope.chatSplitTopBar,
                directoryOwner = directory.directoryOwner,
                session = session,
                activeChatProfile = activeChatProfile,
                currentRoom = currentRoom,
                showSessionHistory = showSessionHistory,
                showVerifiedHistory = showVerifiedHistory,
                chatConnection = chatConnection,
                resources = activity::currentHermesResources,
            )
        val toolsEditable = workspaceHandle.access.canEditTarget(session) && session.allowsTaskTools()
        val readingSession =
            rememberRootReadingSession(
                port = accountScope.chatReadingRestore,
                session = session,
                currentRoom = currentRoom,
                currentRoomSlot = currentRoomSlot,
                visibility = historyVisibility,
                resources = activity::currentHermesResources,
            )
        val transcriptAvailable = readingSession.transcriptAvailable
        val timelineReading = readingSession.timelineReading
        val transcriptTools = readingSession.transcriptTools

        fun revealQuestion(location: TimelineLocation?) {
            timelineReading.revealQuestion(location, inboxState::requestLocation)
        }

        val inboxItems =
            rememberInboxItems(
                state,
                collaboration.groups,
                workspaceHandle.access::canDisplayProfile,
                workspaceHandle.taskAccess,
                workspaceHandle.taskAccess::sessionHidden,
            )
        val pendingGroups = pendingGroupsFor(inboxItems, minimal)
        val pendingGroupBanner: @Composable () -> Unit = { PendingGroupBanner(pendingGroups, inboxState, minimal) }
        val scheduleProfile = currentRoom?.profile ?: session.botProfile ?: workspaceHandle.access.nextRoute()
        val forkHost =
            rememberRootForkHost(
                identity = identity,
                workspace = workspaceHandle,
                directory = directory,
                groups = collaboration.groups,
                session = session,
                navigation = navigation,
                turnRuntime = turnRuntime,
                sessionOpener = sessionNavigation,
                revealDestinationChat = ::revealDestinationChat,
            )
        val forkAction = forkHost.forkAction
        val forkContext = forkHost.forkContext
        val planSubmitter = forkHost.planSubmitter
        val forkCoordinator = forkHost.coordinator
        val resultHost =
            rememberRootResultAndInboxHost(
                identity = identity,
                workspace = workspaceHandle,
                directory = directory,
                groups = collaboration.groups,
                accountLibrary = collaboration.accountLibrary,
                activity = activity,
                inboxState = inboxState,
                parity = parity,
                navigation = navigation,
                scheduleNavigation = scheduleNavigation,
                sessionNavigation = sessionNavigation,
                timelineReading = timelineReading,
                session = session,
                currentRoom = currentRoom,
                currentRoomSlot = currentRoomSlot,
                transcriptAvailable = transcriptAvailable,
                inboxItems = inboxItems,
                branchCount = forkHost.branchCount,
                approvalJobSelections = approvalJobSelections,
                revealDestinationChat = ::revealDestinationChat,
            )
        val resultAccess = resultHost.access
        val resultCoordinator = resultHost.coordinator

        fun entryMatchesCurrent(entry: DirectorySession): Boolean =
            directory.directoryOwner.directoryRouter
                .identityIndex()
                .findLocalSession(entry, state.sessions.values) === state.current

        fun localSnapshot(target: SessionState): UnreadSnapshot =
            resultAccess.localSnapshot(
                target,
                state,
                directory.directoryOwner.directoryRouter,
                workspaceHandle.access::canListSessions,
            )

        val memberApprovalState =
            rememberGroupMemberApprovalState(workspaceHandle.profiles, currentRoom?.key) { hint ->
                state.hint = hint
            }

        fun openMemberApproval(member: HostedGroupMember) =
            memberApprovalState.openForSession(
                member = member,
                activeRoom = currentRoom,
                slot = currentRoomSlot,
                groups = collaboration.groups,
                taskAccess = workspaceHandle.taskAccess,
                state = state,
                session = session,
            )

        val approvalActive = memberApprovalState.isActive()
        val roomProfile =
            currentRoom?.profile ?: session.botProfile ?: workspaceHandle.access.nextRoute() ?: workspaceHandle.primaryBot
        val homeMotion = rememberSlidingMotion(navigation.tab.ordinal)
        val homeNav =
            rememberRootHomeNavigationOwner(
                activity = activity,
                identity = identity,
                workspace = workspaceHandle,
                accountLibrary = collaboration.accountLibrary,
                navigation = navigation,
                scheduleNavigation = scheduleNavigation,
                searchState = searchState,
                parity = parity,
                sessionNavigation = sessionNavigation,
                drawer = drawer,
                inboxState = inboxState,
                leaveFork = forkAction::leave,
                revealDestinationChat = ::revealDestinationChat,
            )
        homeNav.PendingStandardModeHost()
        RootHiddenResultAndRoomsHost(
            resultInbox = directory.resultInbox,
            groups = collaboration.groups,
            access = workspaceHandle.access,
            minimal = identity.minimal,
            homeNav = homeNav,
            coordinator = resultCoordinator,
            pendingGroups = pendingGroups,
        )
        RootStartupEntryEffects(
            identity = identity,
            workspace = workspaceHandle,
            groups = collaboration.groups,
            activity = activity,
            session = session,
            showVerifiedHistory = showVerifiedHistory,
            usageMode = usageMode,
            homeNav = homeNav,
            initialPage = initialPage,
            resultLock = resultCoordinator.resultLock,
        )
        val batchAccess =
            conversationBatchAccess(
                api = identity.api,
                state = identity.state,
                profiles = workspaceHandle.profiles,
                sprint = workspaceHandle.sprint,
                taskAccess = workspaceHandle.taskAccess,
                organization = directory.organization,
                directoryOwner = directory.directoryOwner,
                onUnauthorized = workspaceHandle.lifecycle::handle401,
                expectedAuth = identity.state.authGeneration,
                onNewChat = sessionNavigation::newChat,
            )
        homeNav.BackToMessagesHandler(multiSelectDeleteMode, workspace, drawer, groupWorkgroup)
        val updatePanel = rememberRootUpdatePanelState(api.origin.toString(), state.authGeneration)
        val taskPreview = rememberWorkspaceTaskPreviewController(navigation, workspace, workspaceHandle.taskAccess)
        taskPreview.Sheet()

        fun hasPendingReview(): Boolean =
            taskPreview.isOpen ||
                groupWorkgroup.hasPendingOverlay ||
                activity.pendingParityAction != null ||
                activity.assistDraft != null ||
                collaboration.accountLibrary.hasPendingDraft ||
                sharedContent.receiverVisible(firstQuestionUi.showPicker()) ||
                memberApprovalState.memberId != null ||
                workspaceHandle.sprint.pendingModelConfirmFor(session) != null ||
                navigation.pendingStandard != null ||
                accountScope.accountSwitch.isSwitching ||
                updatePanel.open ||
                inboxState.showResults ||
                inboxState.openResult != null ||
                inboxState.requestedResult != null ||
                transcriptTools.isOpen

        val guidance =
            rememberRootGuidanceHost(
                state = identity.state,
                profiles = workspaceHandle.profiles,
                wave2 = workspaceHandle.wave2,
                parity = parity,
                navigation = navigation,
                session = session,
                currentRoom = currentRoom,
                showSessionHistory = showSessionHistory,
                multiSelectDeleteMode = multiSelectDeleteMode,
                inboxState = inboxState,
                hasPendingReview = ::hasPendingReview,
            )
        accountScope.ProvideAccountClients {
            WorkspaceShell(
                profiles = workspaceHandle.profiles,
                library = collaboration.accountLibrary,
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
                        workspaceHandle.wave2.splitState.activePane != null ||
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
                signedIn = state.logged,
            ) {
                val uiAuth = state.authGeneration
                val minimalBlocked =
                    minimal && (currentRoom != null || session.hostedRoomKey != null || isExternalChannelSource(session.sourceChannel))
                val projectAccess =
                    createRootProjectSessionAccess(
                        api = identity.api,
                        state = identity.state,
                        profiles = workspaceHandle.profiles,
                        sprint = workspaceHandle.sprint,
                        access = workspaceHandle.access,
                        wave2 = workspaceHandle.wave2,
                        onDirectoryChanged = directory.directoryOwner.directoryPolling::changed,
                        uiAuth = uiAuth,
                    )
                val catalog =
                    rememberInboxProjects(
                        api.nativeGateway,
                        workspaceHandle.profiles,
                        workspaceHandle.access.verifiedRoutes,
                        projectAccess,
                        required = navigation.page == HomePage.Projects || navigation.projectFilter != null || drawer.isOpen,
                        onUnauthorized = { workspaceHandle.lifecycle.handle401(uiAuth) },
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
                        workspace != null ||
                            multiSelectDeleteMode ||
                            transcriptTools.isOpen ||
                            workspaceHandle.wave2.splitState.activePane != null,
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
                        identity = identity,
                        workspace = workspaceHandle,
                        directory = directory,
                        groups = collaboration.groups,
                        accountSwitch = accountScope.accountSwitch,
                        dashboard = activity.dashboard,
                        batchAccess = batchAccess,
                        searchHost = searchHost,
                        resultAccess = resultAccess,
                        sessionNavigation = sessionNavigation,
                        turnCommands = turnRuntime.commands,
                        groupWorkgroup = groupWorkgroup,
                        navigation = navigation,
                        inboxItems = inboxItems,
                        inboxState = inboxState,
                        currentRoom = currentRoom,
                        needsFeed = widget || showFeed || needsDrawerCounts,
                        localSnapshot = ::localSnapshot,
                        entryMatchesCurrent = ::entryMatchesCurrent,
                        revealDestinationChat = ::revealDestinationChat,
                        onOpenServerSettings = {
                            workspace =
                                HermesWorkspace.Settings(
                                    profile = botPreferences.activeProfile ?: workspaceHandle.primaryBot,
                                    initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
                                )
                        },
                    )
                val currentInbox by rememberUpdatedState(inboxItems)
                val currentFeed by rememberUpdatedState(feedController.feed)
                homeNav.KeyboardAdjacentNavigationEffect(
                    uiAuth = uiAuth,
                    session = session,
                    currentFeedProvider = { currentFeed },
                    hasPendingReview = ::hasPendingReview,
                    saveReadingPositionNow = workspaceHandle.access::saveReadingPositionNow,
                    openMessage = feedController.openMessage,
                )
                val handoffHost =
                    rememberRootForegroundHandoffHost(
                        identity = identity,
                        workspace = workspaceHandle,
                        activity = activity,
                        session = session,
                        currentRoom = currentRoom,
                        homeNav = homeNav,
                        resultLock = resultCoordinator.resultLock,
                        mobileActions = mobileActions,
                        multiSelectDeleteMode = multiSelectDeleteMode,
                        currentFeed = currentFeed,
                        hasPendingReview = ::hasPendingReview,
                        leaveFork = forkAction::leave,
                    )
                val activityPreview =
                    RootActivityTaskPreviewOwner(
                        state = identity.state,
                        profiles = workspaceHandle.profiles,
                        access = workspaceHandle.access,
                        taskAccess = workspaceHandle.taskAccess,
                        groups = collaboration.groups,
                        transcriptsProvider = { directory.directoryOwner.transcripts },
                        controller = taskPreview,
                        navigation = navigation,
                        scheduleNavigation = scheduleNavigation,
                        parity = parity,
                        inboxState = inboxState,
                        resultAccess = resultAccess,
                        resultCoordinator = resultCoordinator,
                        feedController = feedController,
                        handoffCoordinator = handoffHost.coordinator,
                        currentInbox = { currentInbox },
                        currentFeed = { currentFeed },
                        hasPendingReview = ::hasPendingReview,
                        entryMatchesCurrent = ::entryMatchesCurrent,
                    )
                val directoryContent: @Composable (HomeTab) -> Unit = { tab ->
                    RootDirectoryWorkspaceHost(
                        tab = tab,
                        services = identity.api.services,
                        profiles = workspaceHandle.profiles,
                        artifacts = collaboration.accountLibrary.visible,
                        feedController = feedController,
                        homeNav = homeNav,
                        inboxItems = inboxItems,
                        mobileHandoffs = handoffHost.mobileHandoffs,
                        results = resultAccess.resultEntries,
                        activityPreview = activityPreview,
                        onOpenResult = resultCoordinator::showResultDetails,
                    )
                }
                WorkspaceWidgetBridge(
                    activity = activity,
                    dashboardAccount = identity.dashboardAccount,
                    profiles = workspaceHandle.profiles,
                    access = workspaceHandle.access,
                    minimal = identity.minimal,
                    feedController = feedController,
                    inbox = inboxItems,
                    canOpen = homeNav::canChangeTab,
                    onMessages = {
                        homeNav.backToMessages()
                        homeNav.navigateTab(HomeTab.Conversations)
                    },
                    onNewChat = { sessionNavigation.openBotDraft(it, uiAuth) },
                    visible = widget,
                )
                RootHomeAndDrawerHost(
                    palette = p,
                    identity = identity,
                    workspace = workspaceHandle,
                    directory = directory,
                    collaboration = collaboration,
                    botCreator = accountScope.botCreator,
                    usageMode = usageMode,
                    homeState = homeState,
                    feedController = feedController,
                    homeNav = homeNav,
                    handoffHost = handoffHost,
                    directoryFilters = directoryFilters,
                    batchAccess = batchAccess,
                    searchHost = searchHost,
                    resultAccess = resultAccess,
                    resultCoordinator = resultCoordinator,
                    inboxItems = inboxItems,
                    catalog = catalog,
                    projectAccess = projectAccess,
                    minimalBlocked = minimalBlocked,
                    wideRecents = wideRecents,
                    onLeaveFork = forkAction::leave,
                    showMeeting = ::showMeeting,
                    pendingGroupBanner = pendingGroupBanner,
                ) { openSidebar ->
                    ChatTopBarAndSplitChrome(
                        session = session,
                        uiAuth = uiAuth,
                        activeChatProfile = activeChatProfile,
                        currentRoom = currentRoom,
                        currentRoomSlot = currentRoomSlot,
                        roomProfile = roomProfile,
                        showSessionHistory = showSessionHistory,
                        showVerifiedHistory = showVerifiedHistory,
                        mixedForkHistory = mixedForkHistory,
                        toolsEditable = toolsEditable,
                        transcriptAvailable = transcriptAvailable,
                        scheduleProfile = scheduleProfile,
                        controlSync = controlSync,
                        port = accountScope.chatSplitTopBar,
                        inputTask = accountScope.chatInputTask,
                        historyLoader = directory.directoryOwner.historyLoader,
                        activity = activity,
                        homeNav = homeNav,
                        attachmentIntake = attachmentIntake,
                        turnCommands = turnRuntime.commands,
                        displaySettings = displaySettings,
                        transcriptTools = transcriptTools,
                        forkContext = forkContext,
                        forkCoordinator = forkCoordinator,
                        groupWorkgroup = groupWorkgroup,
                        firstQuestionUi = firstQuestionUi,
                        sharedContent = sharedContent,
                        searchHost = searchHost,
                        timelineReading = timelineReading,
                        feedController = feedController,
                        resultAccess = resultAccess,
                        resultCoordinator = resultCoordinator,
                        libraryActions = libraryActions,
                        openSidebar = openSidebar,
                        hasPendingReview = ::hasPendingReview,
                        localSnapshot = ::localSnapshot,
                        revealQuestion = ::revealQuestion,
                        showMeeting = ::showMeeting,
                    ) { chrome ->
                        ChatReadingAndBannersHost(
                            target = chrome.target,
                            port = accountScope.chatReadingRestore,
                            readingSession = readingSession,
                            activity = activity,
                            chatHeight = chrome.chatHeight,
                            mixedForkHistory = mixedForkHistory,
                            panelVisible = chrome.panelVisible,
                            homeNav = homeNav,
                            wave2 = workspaceHandle.wave2,
                            referenceControls = chrome.draftTargets.referenceControls,
                            mobileActions = mobileActions,
                            handoffHost = handoffHost,
                            feedController = feedController,
                            resultAccess = resultAccess,
                            resultCoordinator = resultCoordinator,
                            displayChoice = displaySettings.choice,
                            hasPendingReview = ::hasPendingReview,
                            onRetryHistory = turnRuntime.coldStartRestore::retryHistory,
                            pendingGroupBanner = pendingGroupBanner,
                            directoryOwner = directory.directoryOwner,
                            personalAccess = workspaceHandle.personalAccess,
                            persistence = workspaceHandle.persistence,
                            localSnapshot = ::localSnapshot,
                        ) { readingState ->
                            ChatConversationBodyHost(
                                chrome = chrome,
                                port = accountScope.chatInputTask,
                                sessionControlPort = accountScope.chatSplitTopBar,
                                turnCommands = turnRuntime.commands,
                                homeNav = homeNav,
                                readingState = readingState,
                                readingSession = readingSession,
                                attachmentIntake = attachmentIntake,
                                accountLibrary = collaboration.accountLibrary,
                                feedController = feedController,
                                resultCoordinator = resultCoordinator,
                                approvalJobSelections = approvalJobSelections,
                                webDraft = webDraft,
                                forkAction = forkAction,
                                forkContext = forkContext,
                                forkCoordinator = forkCoordinator,
                                libraryActions = libraryActions,
                                hasPendingReview = ::hasPendingReview,
                                onRetryHistory = turnRuntime.coldStartRestore::retryHistory,
                                openMemberApproval = ::openMemberApproval,
                                showMeeting = ::showMeeting,
                                onSwitchServer = onSwitchServer,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                ArchiveUndoBar(
                    directory.archives,
                    feedController.shelves,
                    session,
                    visible = !minimal && workspace == null && !inboxState.showResults && inboxState.openResult == null,
                    list = navigation.page != HomePage.Chat || drawer.currentValue == DrawerValue.Open,
                    botLabels = workspaceHandle.profiles.summaries.mapValues { (k, v) -> v.label.ifBlank { k } },
                )
                CollaborationOverlaysHost(
                    groupState = groupWorkgroup,
                    identity = identity,
                    workspace = workspaceHandle,
                    groups = collaboration.groups,
                    workgroupStore = collaboration.workgroupStore,
                    turnCommands = turnRuntime.commands,
                    session = session,
                    sessionOpener = sessionNavigation,
                    revealDestinationChat = ::revealDestinationChat,
                )
                WorkgroupInviteHost(
                    groupState = groupWorkgroup,
                    meetingController = meetingController,
                    state = identity.state,
                    profiles = workspaceHandle.profiles,
                    access = workspaceHandle.access,
                    groups = collaboration.groups,
                    workgroupStore = collaboration.workgroupStore,
                    attachmentStore = collaboration.attachmentStore,
                    session = session,
                )
                CurrentGroupRoomSheetsHost(
                    groupState = groupWorkgroup,
                    state = identity.state,
                    profiles = workspaceHandle.profiles,
                    access = workspaceHandle.access,
                    lifecycle = workspaceHandle.lifecycle,
                    groups = collaboration.groups,
                    groupPeers = collaboration.groupPeers,
                    session = session,
                    currentRoom = currentRoom,
                    memberApprovalState = memberApprovalState,
                    approvalActive = approvalActive,
                    openMemberApproval = ::openMemberApproval,
                    onNewChat = sessionNavigation::newChat,
                )
                DetachedSearchMatchOverlay(
                    searchState = searchState,
                    access = workspaceHandle.access,
                )
                RootWorkspaceLayerHost(
                    identity = identity,
                    workspace = workspaceHandle,
                    directory = directory,
                    collaboration = collaboration,
                    botCreator = accountScope.botCreator,
                    accountSwitch = accountScope.accountSwitch,
                    navigation = navigation,
                    scheduleNavigation = scheduleNavigation,
                    sessionNavigation = sessionNavigation,
                    parity = parity,
                    dashboard = activity.dashboard,
                    loginTabs = activity.loginTabs,
                    displaySettings = displaySettings,
                    themePreferences = activity.themePreferences,
                    savedLogins = savedLogins,
                    onSwitchServer = onSwitchServer,
                    onClaimLegacy = onClaimLegacy,
                    onChangeMode = { homeNav.changeMode(it) },
                    libraryActions = libraryActions,
                    openScheduledInquiry = forkCoordinator::openScheduledInquiry,
                    planSubmitter = planSubmitter,
                    approvalJobSelections = approvalJobSelections,
                    agentActions = resultCoordinator.agentActions,
                    homeState = homeState,
                    directoryContent = directoryContent,
                )
                RootTransferDestinationOverlay(
                    identity = identity,
                    workspace = workspaceHandle,
                    collaboration = collaboration,
                    sessionNavigation = sessionNavigation,
                    scheduleNavigation = scheduleNavigation,
                    libraryActions = libraryActions,
                    attachmentIntake = attachmentIntake,
                    sharedContent = sharedContent,
                    currentAssistDraft = { activity.assistDraft },
                    clearAssistDraft = { activity.assistDraft = null },
                    showFirstQuestion = firstQuestionUi.showPicker(),
                    firstQuestionHost = firstQuestionUi.host,
                    currentRoom = currentRoom,
                    isSameDashboardAccount = {
                        dashboardAccount == null || activity.dashboard.account === dashboardAccount
                    },
                    canReadAssistPage = {
                        dashboardAccount == null ||
                            (activity.dashboard.account === dashboardAccount && PhoneAssist.policy(activity).canRead)
                    },
                    shareAccountLabel = firstQuestionUi::shareAccountLabel,
                    privateDraftRecipient = resultCoordinator::privateDraftRecipient,
                    revealDestinationChat = ::revealDestinationChat,
                )
                RootParityAndDeepLinkTailHost(
                    identity = identity,
                    workspace = workspaceHandle,
                    directory = directory,
                    collaboration = collaboration,
                    turnCommands = turnRuntime.commands,
                    coldStartRestore = turnRuntime.coldStartRestore,
                    subagentControlClient = accountScope.subagentControlClient,
                    activity = activity,
                    searchHost = searchHost,
                    updatePanel = updatePanel,
                    attachmentIntake = attachmentIntake,
                    webDraft = webDraft,
                    resultAccess = resultAccess,
                    resultCoordinator = resultCoordinator,
                    transcriptTools = transcriptTools,
                    timelineReading = timelineReading,
                    forkCoordinator = forkCoordinator,
                    batchAccess = batchAccess,
                    homeNav = homeNav,
                    session = session,
                    currentRoom = currentRoom,
                    revealQuestion = ::revealQuestion,
                    onSwitchServer = onSwitchServer,
                )
            }
        }
    }
}
