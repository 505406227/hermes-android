package app.hermes.android

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/** Captured before submit or observing a newly admitted turn. A restored checkpoint cannot
 * establish the identity of messages saved by a previous Bot with the same profile name. */
internal class ReplyArtifactSource private constructor(
    private val start: TaskLocation,
    private val owner: String,
) {
    fun verified(
        session: SessionState,
        access: TaskAccess,
        index: LibraryArtifactIndex,
    ): ((ChatMsg) -> ChatMsg)? {
        val end = access.locate(session) ?: return null
        val id = (end.historySessionId ?: end.sessionId)?.takeIf(String::isNotBlank) ?: return null
        if (start.owner != end.owner ||
            start.sessionEpoch != end.sessionEpoch ||
            start.sessionKey != end.sessionKey ||
            start.accessRevision != end.accessRevision ||
            start.sessionId != null &&
            start.sessionId != end.sessionId ||
            start.historySessionId != null &&
            start.historySessionId != id ||
            index.sourceOwner(end.owner.profile) != owner
        ) {
            return null
        }
        val history = profileSessionKey(end.owner.profile, id)
        return { it.withArtifactSource(owner, history) }
    }

    fun reanchorAfterAttachment(
        session: SessionState,
        attached: NativeAttachment,
        requestedId: String?,
        aliases: Set<String>,
        access: TaskAccess,
        index: LibraryArtifactIndex,
    ): ReplyArtifactSource? {
        val end = access.locate(session) ?: return null
        val id = (end.historySessionId ?: end.sessionId)?.takeIf(String::isNotBlank) ?: return null
        val requestedOk =
            requestedId.isNullOrBlank() ||
                attached.matches(requestedId, aliases) ||
                attached.storedSessionId == requestedId ||
                attached.resumeSessionId == requestedId
        val allowedHistories =
            setOfNotNull(
                attached.storedSessionId.takeIf(String::isNotBlank),
                attached.sessionId.takeIf(String::isNotBlank),
                attached.resumeSessionId.takeIf(String::isNotBlank),
            )
        if (!requestedOk ||
            start.owner != end.owner ||
            start.sessionEpoch != end.sessionEpoch ||
            start.sessionKey != end.sessionKey ||
            start.accessRevision != end.accessRevision ||
            end.sessionId != attached.resumeSessionId ||
            id !in allowedHistories ||
            index.sourceOwner(end.owner.profile) != owner
        ) {
            return null
        }
        return ReplyArtifactSource(end.copy(historySessionId = id), owner)
    }

    companion object {
        fun capture(
            session: SessionState,
            access: TaskAccess,
            index: LibraryArtifactIndex,
        ): ReplyArtifactSource? {
            val location = access.locate(session) ?: return null
            val owner = index.sourceOwner(location.owner.profile) ?: return null
            return ReplyArtifactSource(location, owner)
        }

        /** Called strictly after a live session.resume succeeds; never from a restored checkpoint alone. */
        fun captureAfterVerifiedResume(
            session: SessionState,
            attached: NativeAttachment,
            access: TaskAccess,
            index: LibraryArtifactIndex,
        ): ReplyArtifactSource? {
            val location = access.locate(session) ?: return null
            val owner = index.sourceOwner(location.owner.profile) ?: return null
            val historyId = location.historySessionId?.takeIf(String::isNotBlank) ?: return null
            val allowedHistories =
                setOfNotNull(
                    attached.storedSessionId.takeIf(String::isNotBlank),
                    attached.sessionId.takeIf(String::isNotBlank),
                    attached.resumeSessionId.takeIf(String::isNotBlank),
                )
            if (location.sessionId != attached.resumeSessionId || historyId !in allowedHistories) return null
            return ReplyArtifactSource(location, owner)
        }
    }
}

private fun TaskLocation.discoverySession(session: SessionState): ArtifactSession? {
    if (!identifies(session) ||
        session.hostedRoomKey != null ||
        session.showingPreview ||
        session.directoryLegacy ||
        session.placeholderSid
    ) {
        return null
    }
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
    index: LibraryArtifactIndex,
    live: Boolean = false,
) {
    val source = target?.discoverySession(session) ?: return
    val expectedOwner = index.sourceOwner(source.profile) ?: return
    val history = profileSessionKey(source.profile, source.sessionId)
    val verifiedRows = rows.filter { it.matchesArtifactSource(history, expectedOwner) }
    if (verifiedRows.isEmpty()) return
    val historyEpoch = session.historyEpoch
    val current = access.captureDirectoryPermission(target.owner, setOf(source.sessionId))
    val label = if (api.phone != null) "本机" else api.origin.host

    fun stillHere() =
        current() &&
            access.resolve(target) === session &&
            session.historyEpoch == historyEpoch &&
            target.discoverySession(session) == source &&
            index.sourceOwner(source.profile) == expectedOwner
    val changed =
        artifactTracker.observe(source, label, verifiedRows) {
            stillHere() &&
                if (live) {
                    rows.singleOrNull()?.let { row ->
                        session.messages.any { it === row }
                    } == true
                } else {
                    session.messages == rows
                }
        }
    if (live && stillHere()) notifyWorkspaceChanges(source, label, changed)
}

internal fun ParityRootState.receiveVerifiedTools(
    api: Api,
    access: TaskAccess,
    editor: SessionState,
    index: LibraryArtifactIndex,
    live: Boolean,
): (List<Part.Tool>) -> Unit {
    val target = access.locate(editor) ?: return {}
    val original = target.discoverySession(editor) ?: return {}
    val expectedOwner = index.sourceOwner(original.profile) ?: return {}
    val history = profileSessionKey(original.profile, original.sessionId)
    val retained = artifactTracker.capture(original)
    val grant = access.captureDirectoryPermission(target.owner, setOf(original.sessionId))
    val epoch = editor.historyEpoch
    val label = if (api.phone != null) "本机" else api.origin.host
    return receive@{ parts ->
        if (!grant() ||
            epoch != editor.historyEpoch ||
            access.resolve(target) !== editor ||
            target.discoverySession(editor) != original ||
            index.sourceOwner(original.profile) != expectedOwner
        ) {
            return@receive
        }
        val verified = parts.filter { it.matchesArtifactSource(history, expectedOwner) }
        if (verified.isEmpty()) return@receive
        val changed = artifactTracker.recordVerifiedTools(original, label, verified, retained)
        if (live && grant() && index.sourceOwner(original.profile) == expectedOwner) notifyWorkspaceChanges(original, label, changed)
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

internal class DiscoveryReview(
    private val access: TaskAccess,
    private val session: SessionState,
    private val index: LibraryArtifactIndex,
) {
    val target = access.locate(session)
    val source = target?.discoverySession(session)
    private val epoch = session.historyEpoch
    private val owner = source?.let { index.sourceOwner(it.profile) }
    private val retained =
        if (target == null || source == null) null else access.captureDirectoryPermission(target.owner, setOf(source.sessionId))

    fun current(
        activeSession: SessionState,
        activeAccess: TaskAccess,
        activeIndex: LibraryArtifactIndex,
    ): Boolean =
        session === activeSession &&
            access === activeAccess &&
            index === activeIndex &&
            target != null &&
            retained?.invoke() == true &&
            session.historyEpoch == epoch &&
            source != null &&
            owner != null &&
            index.observedOwner(source.profile) == owner &&
            access.resolve(target) === session &&
            target.discoverySession(session) == source
}

@Composable
internal fun ConversationDiscoveries(
    api: Api,
    parity: ParityRootState,
    access: TaskAccess,
    session: SessionState,
    index: LibraryArtifactIndex,
    onBack: () -> Unit,
) {
    val review = remember { DiscoveryReview(access, session, index) }
    val target = review.target
    val source = review.source

    fun current() = review.current(session, access, index)

    val tracker = parity.artifactTracker
    var hidden by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf<String?>(null) }
    val items =
        if (current() && source != null) {
            remember(tracker, tracker.revision, source) { tracker.artifactsForSession(source) }
        } else {
            emptyList()
        }
    LaunchedEffect(session.messages, source) {
        if (current()) parity.observeArtifacts(api, access, target, session, session.messages, index)
        loading = false
    }

    fun open(
        item: TrackedArtifact,
        history: Boolean,
    ) {
        if (target == null ||
            !current() ||
            !tracker.current(item, target.owner) ||
            !parity.openForBot(ParityRoute.WorkspaceFiles(), target.owner, RouteFocus.File(item, history))
        ) {
            notice = "成果已变化。请重新选择。"
        }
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
            val reason =
                when {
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
                        notice =
                            when {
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
internal fun ParityRootState.fileLink(
    library: LibraryEditProof,
    access: TaskAccess,
): LibraryFileLink? {
    val item = library.item
    val delivery = item.deliveryReference() ?: return null
    if (!delivery.canEditPreview) return null
    val owner = access.owner(item.profile) ?: return null
    val source = owner.artifactScope(item.sessionId)
    if (!source.valid || !access.retains(owner, source.sessionId)) return null
    val tracker = artifactTracker
    // Observe edits, revocation and replacement versions while either surface is open.
    val revision = tracker.revision
    val proof =
        tracker.artifactsForSession(source).singleOrNull { candidate ->
            candidate.indexOwner == item.indexOwner &&
                candidate.area == FileArea.Workspace &&
                candidate.latest.sourceKind == ArtifactSourceKind.TOOL_OUTPUT &&
                candidate.latest.messageId == item.messageId &&
                candidate.path?.let(::phoneTextDigest) == item.payloadText.substringAfterLast(':')
        } ?: return null
    if (tracker.revision != revision) return null
    val grant = access.captureDirectoryPermission(owner, setOf(source.sessionId))
    val retained = { library.current() && grant() && tracker.current(proof, owner) }
    return LibraryFileLink(proof.latest.edited, retained) {
        retained() && openForBot(ParityRoute.WorkspaceFiles(), owner, RouteFocus.File(proof, false, library))
    }
}
