package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** An invocation, not a value. Two identical links must never share an old confirmation. */
internal class InboundDelivery(
    val action: ParityInboundAction,
    private val account: DashboardAccount,
    private val workspace: ChatState,
) {
    private val login = workspace.authGeneration
    private val gateway = account.api.nativeGateway
    private val authentication = gateway.authenticationGeneration
    val link = (action as? ParityInboundAction.DeepLink)?.link
    val mode = action.launchMode()
    val prompt = (link as? HermesDeepLink.Launch)?.prompt ?: (action as? ParityInboundAction.ExternalHandoff)?.handoff?.prompt
    val sessionId = (link as? HermesDeepLink.Launch)?.sessionId
    val profile = action.explicitProfile() ?: workspace.current.botProfile
    private val grant = profile?.let(gateway::phoneProfileAccess)

    fun retains(
        current: DashboardAccount?,
        state: ChatState,
    ): Boolean =
        current === account &&
            workspace === state &&
            state.logged &&
            state.authGeneration == login &&
            gateway.authenticationGeneration == authentication &&
            grant?.current != false
}

internal fun ParityInboundAction.explicitProfile(): String? =
    when (this) {
        is ParityInboundAction.DeepLink ->
            when (val request = link) {
                is HermesDeepLink.Launch -> request.profile
                is HermesDeepLink.PluginInstall -> request.profile
                is HermesDeepLink.SkillInstall -> request.profile
                is HermesDeepLink.BlueprintInstantiate -> request.profile
                else -> null
            }
        is ParityInboundAction.LauncherShortcut -> parsed.botProfile.takeIf { parsed.kind == LauncherShortcutKind.OPEN_BOT }
        is ParityInboundAction.ExternalHandoff -> handoff.profile
        else -> null
    }

internal fun ParityInboundAction.launchMode(): HermesLaunchTargetMode? =
    when (this) {
        is ParityInboundAction.DeepLink -> (link as? HermesDeepLink.Launch)?.mode
        is ParityInboundAction.ExternalHandoff -> HermesLaunchTargetMode.NEW_CHAT
        is ParityInboundAction.LauncherShortcut ->
            when (parsed.kind) {
                LauncherShortcutKind.VOICE_INPUT -> HermesLaunchTargetMode.VOICE
                LauncherShortcutKind.NEW_CHAT, LauncherShortcutKind.OPEN_BOT -> HermesLaunchTargetMode.NEW_CHAT
            }
        is ParityInboundAction.QuickTile ->
            when (mode) {
                QuickTileActionMode.LIVE_VOICE -> HermesLaunchTargetMode.VOICE
                QuickTileActionMode.COMMAND_CENTER -> HermesLaunchTargetMode.COMMAND_CENTER
                QuickTileActionMode.NEW_CHAT -> HermesLaunchTargetMode.NEW_CHAT
                QuickTileActionMode.LAST_CHAT -> HermesLaunchTargetMode.CHAT
            }
        ParityInboundAction.HealthConnectPermissionsRationale -> null
    }

internal data class InboundSession(
    val directory: DirectorySession?,
    val local: TaskLocation?,
    val epoch: Long?,
)

/** A link can name only an already known, unambiguous private session of its owner. */
internal fun DirectorySession.allowsWorkspaceTarget(
    profile: String?,
    denied: (String) -> Boolean,
): Boolean =
    sessionId.sessionProfile() == profile &&
        allKnownKeys().all { key ->
            val raw = key.rawSessionId()
            val bound = key.sessionProfile()
            (bound == null || bound == profile && key == profileSessionKey(profile, raw)) &&
                raw.isNotBlank() &&
                raw.sessionProfile() == null &&
                !denied(raw)
        }

internal fun resolveInboundSession(
    owner: TaskOwner,
    rawId: String,
    state: ChatState,
    access: TaskAccess,
    draft: Boolean,
): InboundSession? {
    if (rawId.isBlank() || rawId.sessionProfile() != null || !access.retains(owner, rawId)) return null
    val profile = owner.profile
    val key = profileSessionKey(profile, rawId)
    val matches = state.directory.sessions().filter { it.sessionId == key || it.storedSessionId == key }
    if (matches.size > 1) return null
    val row = matches.singleOrNull()
    if (row != null &&
        (
            !row.allowsWorkspaceTarget(profile) { !access.retains(owner, it) } ||
                draft &&
                (row.archived || row.isExternalChannel || row.isUnknownSource)
        )
    ) {
        return null
    }
    val locals =
        state.sessions.values.filter {
            it.botProfile == profile && (it.sessionId == rawId || it.storedSessionId == rawId)
        }
    if (locals.size > 1) return null
    val local = row?.findLocal(state.sessions.values) ?: locals.singleOrNull()
    if (local == null) return row?.let { InboundSession(it, null, null) }
    if (local.hostedRoomKey != null ||
        local.placeholderSid ||
        local.stale ||
        local.botProfile != profile ||
        draft &&
        row != null &&
        row.storedSessionId.rawSessionId() != local.historySessionId ||
        locals.any { it !== local } ||
        draft &&
        (local.directoryViewOnly || isExternalChannelSource(local.sourceChannel))
    ) {
        return null
    }
    val location = access.locate(local)?.takeIf { it.owner == owner } ?: return null
    return InboundSession(row, location, local.historyEpoch)
}

internal fun resolveLatestAuthorizedChatSession(
    owner: TaskOwner,
    state: ChatState,
    access: TaskAccess,
): InboundSession? {
    val directoryRows = state.directory.sessions()
    val directoryMatch =
        directoryRows
            .filter { row ->
                row.allowsWorkspaceTarget(owner.profile) { !access.retains(owner, it) } &&
                    !row.archived &&
                    !row.isExternalChannel &&
                    !row.isUnknownSource
            }.sortedWith(
                compareByDescending<DirectorySession> { maxOf(it.lastActiveAt, it.startedAt) }
                    .thenBy { it.sessionId },
            ).firstNotNullOfOrNull { row ->
                val rawId = row.sessionId.rawSessionId()
                val candidate =
                    resolveInboundSession(owner, rawId, state, access, draft = false)
                        ?: return@firstNotNullOfOrNull null
                val local =
                    if (candidate.local != null) {
                        access.resolve(candidate.local) ?: return@firstNotNullOfOrNull null
                    } else {
                        null
                    }
                if (local != null && (local.archivedKnown || isExternalChannelSource(local.sourceChannel))) {
                    null
                } else {
                    candidate
                }
            }
    if (directoryMatch != null) return directoryMatch
    return state.sessions.values
        .filter { session ->
            val sid = session.sessionId?.takeIf(String::isNotBlank) ?: return@filter false
            val storedSid = session.storedSessionId?.takeIf(String::isNotBlank)
            val blockedByDirectory = isBlockedByDirectory(directoryRows, owner, access, sid, storedSid)
            val ambiguous =
                state.sessions.values.count {
                    it.botProfile == owner.profile && (it.sessionId == sid || it.storedSessionId == sid)
                } != 1
            session.botProfile == owner.profile &&
                session.hostedRoomKey == null &&
                !session.placeholderSid &&
                !session.stale &&
                !session.archivedKnown &&
                !isExternalChannelSource(session.sourceChannel) &&
                sid.sessionProfile() == null &&
                access.retains(owner, sid) &&
                (storedSid == null || (storedSid.sessionProfile() == null && access.retains(owner, storedSid))) &&
                !blockedByDirectory &&
                !ambiguous &&
                access.locate(session)?.takeIf { it.owner == owner } != null
        }.sortedWith(
            compareByDescending<SessionState> { maxOf(it.localMessageActivityAt, it.updatedAt) }
                .thenBy { it.sessionId.orEmpty() },
        ).firstNotNullOfOrNull { session ->
            val location = access.locate(session)?.takeIf { it.owner == owner } ?: return@firstNotNullOfOrNull null
            InboundSession(directory = null, local = location, epoch = session.historyEpoch)
        }
}

private fun isBlockedByDirectory(
    directoryRows: List<DirectorySession>,
    owner: TaskOwner,
    access: TaskAccess,
    sid: String,
    storedSid: String?,
): Boolean {
    val sidKey = profileSessionKey(owner.profile, sid)
    val storedKey = storedSid?.let { profileSessionKey(owner.profile, it) }
    return directoryRows.any { row ->
        val knownKeys = row.allKnownKeys()
        val matchesRow =
            sidKey in knownKeys ||
                (storedKey != null && storedKey in knownKeys)
        matchesRow &&
            (
                row.archived ||
                    row.isExternalChannel ||
                    row.isUnknownSource ||
                    !row.allowsWorkspaceTarget(owner.profile) { !access.retains(owner, it) }
            )
    }
}

internal data class InboundReview(
    val owner: TaskOwner,
    val session: InboundSession?,
    val draft: PrivateDraftRecipient?,
    val origin: TaskLocation?,
)

internal fun InboundDelivery.review(
    state: ChatState,
    profile: String,
    access: TaskAccess,
    recipient: (String) -> PrivateDraftRecipient?,
): InboundReview? {
    val owner = access.owner(profile) ?: return null
    val session = sessionId?.let { resolveInboundSession(owner, it, state, access, prompt != null) ?: return null }
    val draft = if (prompt != null && session == null) recipient(profile) ?: return null else null
    val isQuickTileLastChat =
        action is ParityInboundAction.QuickTile && action.mode == QuickTileActionMode.LAST_CHAT
    if (isQuickTileLastChat) {
        val current = state.current
        val currentSid = current.sessionId?.takeIf(String::isNotBlank)
        val currentStoredSid = current.storedSessionId?.takeIf(String::isNotBlank)
        val currentMatchesActiveRealChat =
            current !== state.composer &&
                !current.placeholderSid &&
                currentSid != null &&
                current.hostedRoomKey == null &&
                !current.stale &&
                !current.archivedKnown &&
                !isExternalChannelSource(current.sourceChannel) &&
                currentSid.sessionProfile() == null &&
                access.retains(owner, currentSid) &&
                (
                    currentStoredSid == null ||
                        (currentStoredSid.sessionProfile() == null && access.retains(owner, currentStoredSid))
                ) &&
                !isBlockedByDirectory(state.directory.sessions(), owner, access, currentSid, currentStoredSid)
        val activeOrigin =
            if (currentMatchesActiveRealChat) {
                access.locate(current)?.takeIf { it.owner == owner }
            } else {
                null
            }
        if (activeOrigin != null) {
            return InboundReview(owner, session = null, draft = null, origin = activeOrigin)
        }
        val latest = resolveLatestAuthorizedChatSession(owner, state, access)
        if (latest != null) {
            return InboundReview(owner, session = latest, draft = null, origin = null)
        }
        return InboundReview(
            owner,
            session = null,
            draft = null,
            origin = access.locate(current)?.takeIf { it.owner == owner },
        )
    }
    val currentChat =
        session == null &&
            draft == null &&
            mode == HermesLaunchTargetMode.CHAT &&
            action.explicitProfile() == null
    val origin = if (currentChat) access.locate(state.current)?.takeIf { it.owner == owner } ?: return null else null
    return InboundReview(owner, session, draft, origin)
}

private fun InboundDelivery.summary(): Pair<String, String> {
    if (requiresParityConfirmation(action)) parityConfirmationSummary(action)?.let { return it }
    if (link is HermesDeepLink.ConnectionsDone) return "查看连接状态？" to "请在连接器页面核对结果。"
    val destination =
        when (mode) {
            HermesLaunchTargetMode.FILES -> "工作区文件"
            HermesLaunchTargetMode.VOICE -> "语音对话"
            HermesLaunchTargetMode.COMMAND_CENTER -> "任务进度"
            else -> null
        }
    if (prompt != null) {
        val target = if (sessionId == null) "新对话" else "所选对话"
        return "加入草稿？" to "内容将追加到$target，不会发送。" + (destination?.let { "随后打开$it。" } ?: "")
    }
    return "打开${destination ?: if (mode == HermesLaunchTargetMode.NEW_CHAT) "新对话" else "对话"}？" to ""
}

@Composable
internal fun InboundReviewHost(
    delivery: InboundDelivery,
    account: () -> DashboardAccount?,
    state: ChatState,
    profiles: BotProfileStore,
    access: TaskAccess,
    recipient: (String) -> PrivateDraftRecipient?,
    claim: () -> Boolean,
    onOpen: (InboundReview) -> Boolean,
    onPermissions: () -> Unit,
    notify: (String) -> Unit,
) {
    key(delivery) {
        InboundReviewBody(delivery, account, state, profiles, access, recipient, claim, onOpen, onPermissions, notify)
    }
}

@Composable
private fun InboundReviewBody(
    delivery: InboundDelivery,
    account: () -> DashboardAccount?,
    state: ChatState,
    profiles: BotProfileStore,
    access: TaskAccess,
    recipient: (String) -> PrivateDraftRecipient?,
    claim: () -> Boolean,
    onOpen: (InboundReview) -> Boolean,
    onPermissions: () -> Unit,
    notify: (String) -> Unit,
) {
    fun drop(message: String) {
        if (claim()) notify(message)
    }
    val link = delivery.link
    if (link is HermesDeepLink.Unsupported) {
        LaunchedEffect(Unit) { drop(link.reason) }
        return
    }
    if (!delivery.retains(account(), state) || !access.active) {
        LaunchedEffect(Unit) { drop(CHANGED_ROUTE_OWNER) }
        return
    }
    if (delivery.action == ParityInboundAction.HealthConnectPermissionsRationale) {
        LaunchedEffect(Unit) {
            if (claim() && delivery.retains(account(), state)) onPermissions()
        }
        return
    }
    if (profiles.directoryDenied) {
        LaunchedEffect(Unit) { drop(CHANGED_ROUTE_OWNER) }
        return
    }
    if (!state.queueRestoreReady || !state.restored) return
    val profile = delivery.profile ?: state.current.botProfile ?: profiles.directory?.defaultProfile
    if (profile == null || profiles.directory == null) {
        AlertDialog(
            onDismissRequest = { claim() },
            title = { Text("尚未获取 Bot 列表") },
            text = { Text("请检查连接。列表更新后再核对目标。") },
            confirmButton = { TextButton(onClick = { claim() }) { Text("取消") } },
        )
        return
    }
    val review = remember { delivery.review(state, profile, access, recipient) }
    val sessionPermission =
        remember {
            review?.let { selected ->
                val keys =
                    buildSet<String> {
                        delivery.sessionId?.let { add(it) }
                        selected.session
                            ?.directory
                            ?.allKnownKeys()
                            ?.let { addAll(it) }
                        selected.session
                            ?.local
                            ?.sessionId
                            ?.let { add(it) }
                        selected.session
                            ?.local
                            ?.historySessionId
                            ?.let { add(it) }
                    }
                access.captureDirectoryPermission(selected.owner, keys)
            }
        }
    val valid =
        review != null &&
            sessionPermission?.invoke() == true &&
            delivery.review(state, profile, access, recipient) == review
    if (review == null || !valid) {
        LaunchedEffect(Unit) { drop("找不到原目标或权限已变化。请检查后重新打开。") }
        return
    }
    val grant = remember { account()?.api?.nativeGateway?.phoneProfileAccess(profile) }
    var revoked by remember { mutableStateOf(false) }
    LaunchedEffect(grant) {
        grant?.awaitRevocation()
        revoked = true
        drop(CHANGED_ROUTE_OWNER)
    }
    if (revoked) return

    fun open() {
        if (!claim()) return
        if (grant?.current != true ||
            sessionPermission?.invoke() != true ||
            !delivery.retains(account(), state) ||
            delivery.review(state, profile, access, recipient) != review ||
            !onOpen(review)
        ) {
            notify("未能打开原目标。请检查权限和当前草稿后重试。")
        }
    }
    val needsReview =
        delivery.action is ParityInboundAction.DeepLink ||
            delivery.action is ParityInboundAction.ExternalHandoff ||
            delivery.mode == HermesLaunchTargetMode.VOICE
    if (!needsReview) {
        LaunchedEffect(Unit) { open() }
        return
    }
    val (title, explanation) = delivery.summary()
    AlertDialog(
        onDismissRequest = { claim() },
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${review.owner.server} · $profile", style = MaterialTheme.typography.labelLarge)
                delivery.sessionId?.let { Text("对话 $it") }
                if (explanation.isNotBlank()) Text(explanation)
                delivery.prompt?.let { Text(it) }
            }
        },
        confirmButton = { TextButton(onClick = ::open) { Text(if (delivery.prompt == null) "打开" else "加入草稿") } },
        dismissButton = { TextButton(onClick = { claim() }) { Text("取消") } },
    )
}
