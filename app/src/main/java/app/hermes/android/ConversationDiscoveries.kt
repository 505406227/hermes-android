package app.hermes.android

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

private fun TaskLocation.discoverySession(session: SessionState): ArtifactSession? {
    if (!identifies(session) || session.hostedRoomKey != null || session.showingPreview ||
        session.directoryLegacy || session.placeholderSid
    ) return null
    val id = historySessionId ?: sessionId ?: return null
    return owner.artifactScope(id).takeIf { it.valid }
}

/** Read only already-available, confirmed answers. Do not attach, mark read or follow links. */
internal suspend fun ParityRootState.observeArtifacts(
    api: Api,
    access: TaskAccess,
    target: TaskLocation?,
    session: SessionState,
    rows: List<ChatMsg>,
    live: Boolean = false,
) {
    val source = target?.discoverySession(session) ?: return
    val historyEpoch = session.historyEpoch
    val current = access.captureDirectoryPermission(target.owner, setOf(source.sessionId))
    val label = if (api.phone != null) "本机" else api.origin.host
    fun stillHere() = current() && access.resolve(target) === session && session.historyEpoch == historyEpoch &&
        target.discoverySession(session) == source
    val changed = artifactTracker.observe(source, label, rows) {
        stillHere() && if (live) rows.singleOrNull()?.let { row ->
            session.messages.any { it === row }
        } == true else session.messages == rows
    }
    if (live && stillHere()) notifyWorkspaceChanges(source, label, changed)
}

internal fun ParityRootState.receiveVerifiedTools(
    api: Api,
    access: TaskAccess,
    editor: SessionState,
    live: Boolean,
): (List<Part.Tool>) -> Unit {
    val target = access.locate(editor) ?: return {}
    val original = target.discoverySession(editor) ?: return {}
    val retained = artifactTracker.capture(original)
    val grant = access.captureDirectoryPermission(target.owner, setOf(original.sessionId))
    val epoch = editor.historyEpoch
    val label = if (api.phone != null) "本机" else api.origin.host
    return receive@{ parts ->
        if (!grant() || epoch != editor.historyEpoch || access.resolve(target) !== editor ||
            target.discoverySession(editor) != original
        ) return@receive
        val changed = artifactTracker.recordVerifiedTools(original, label, parts, retained)
        if (live && grant()) notifyWorkspaceChanges(original, label, changed)
    }
}

private fun ParityRootState.notifyWorkspaceChanges(
    source: ArtifactSession,
    label: String,
    changed: List<TrackedArtifact>,
) {
    for (item in changed) {
        val path = item.path ?: continue
        if (item.area != FileArea.Workspace || item.latest.sourceKind != ArtifactSourceKind.TOOL_OUTPUT) continue
        webPreviewHost.notifyAgentUpdatedArtifact(
            WebPreviewProvenance(source.server, source.account, source.profile, source.sessionId, label, path),
            path,
        )
    }
}

@Composable
internal fun ConversationDiscoveries(
    api: Api,
    parity: ParityRootState,
    access: TaskAccess,
    session: SessionState,
    onBack: () -> Unit,
) {
    val target = remember { access.locate(session) }
    val source = remember { target?.discoverySession(session) }
    val epoch = remember { session.historyEpoch }
    val retained = remember {
        if (target == null || source == null) null else access.captureDirectoryPermission(target.owner, setOf(source.sessionId))
    }
    fun current() = target != null && retained?.invoke() == true && session.historyEpoch == epoch &&
        access.resolve(target) === session && target.discoverySession(session) == source
    val tracker = parity.artifactTracker
    var hidden by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf<String?>(null) }
    val items = if (current() && source != null) {
        remember(tracker, tracker.revision, source) { tracker.artifactsForSession(source) }
    } else emptyList()
    LaunchedEffect(session.messages, source) {
        if (current()) parity.observeArtifacts(api, access, target, session, session.messages)
        loading = false
    }
    fun open(item: TrackedArtifact, history: Boolean) {
        if (target == null || !current() || !tracker.current(item, target.owner) ||
            !parity.openForBot(ParityRoute.WorkspaceFiles(), target.owner, RouteFocus.File(item, history))
        ) notice = "成果已变化。请重新选择。"
    }
    WorkspaceDialog(onClose = onBack) {
        ProfileSettingsLayout("本次对话的成果", onBack) {
            val removed = items.count { !it.isCardVisible }
            val shown = if (hidden) items else items.filter(TrackedArtifact::isCardVisible)
            if (removed > 0) {
                TextButton(onClick = { hidden = !hidden }) {
                    Text(if (hidden) "收起已隐藏的成果" else "查看已隐藏的 $removed 项")
                }
            }
            val reason = when {
                !current() -> "请打开有权限查看的原对话。"
                !loading && items.isEmpty() -> "当前已载入的回复中没有文件或链接。"
                else -> notice
            }
            if (reason != null) SettingsNoticeCard(reason)
            for (item in shown) {
                ArtifactDiscoveryCard(
                    artifact = item,
                    onOpen = { open(item, false) },
                    onViewHistory = { open(item, true) },
                    onDismiss = {
                        notice = when {
                            !current() || !tracker.current(item, target?.owner) -> "成果已变化。请重新选择。"
                            !tracker.setDismissed(item, item.isCardVisible) -> "未能保存显示偏好。请检查手机存储空间。"
                            else -> null
                        }
                    },
                )
            }
        }
    }
}

internal class LibraryFileLink(
    val edited: Boolean,
    val retained: DeliveryPermission,
    val open: () -> Boolean,
)

/** A filename (or a same-named file in the instance root) cannot identify a Bot file. */
internal fun ParityRootState.fileLink(library: LibraryEditProof, access: TaskAccess): LibraryFileLink? {
    val item = library.item
    val delivery = item.deliveryReference() ?: return null
    if (!delivery.canEditPreview) return null
    val owner = access.owner(item.profile) ?: return null
    val source = owner.artifactScope(item.sessionId)
    if (!source.valid || !access.retains(owner, source.sessionId)) return null
    val tracker = artifactTracker
    // Observe edits, revocation and replacement versions while either surface is open.
    val revision = tracker.revision
    val proof = tracker.artifactsForSession(source).singleOrNull { candidate ->
        candidate.area == FileArea.Workspace && candidate.latest.sourceKind == ArtifactSourceKind.TOOL_OUTPUT &&
            candidate.latest.messageId == item.messageId && candidate.path?.let(::phoneTextDigest) == item.payloadText.substringAfterLast(':')
    } ?: return null
    if (tracker.revision != revision) return null
    val grant = access.captureDirectoryPermission(owner, setOf(source.sessionId))
    val retained = { library.current() && grant() && tracker.current(proof, owner) }
    return LibraryFileLink(proof.latest.edited, retained) {
        retained() && openForBot(ParityRoute.WorkspaceFiles(), owner, RouteFocus.File(proof, false, library))
    }
}
