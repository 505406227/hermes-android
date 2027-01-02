package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** A reviewed action captures the exact draft, turn and connection. It never borrows the next turn's id. */
internal data class ImageSteerRequest(
    val turn: LiveTurn,
    val target: RunningTarget?,
    val input: String,
    val files: List<ComposerAttachment>,
    val connection: NativeGatewayConnection?,
    val location: TaskLocation?,
    val accessRevision: Long,
    val route: Long,
    val caption: String = input,
) {
    fun sameDraft(session: SessionState): Boolean =
        session.live === turn &&
            session.accessRevision == accessRevision &&
            !session.previewUnavailable &&
            !session.directoryViewOnly &&
            (location == null || location.sameTurn(session)) &&
            !turn.finished &&
            session.input == input &&
            files == session.draftAttachments &&
            files.onlyImages() &&
            !session.queue.hasSources &&
            session.hostedRoomKey == null

    companion object {
        fun capture(
            session: SessionState,
            turn: LiveTurn,
            location: TaskLocation?,
        ): ImageSteerRequest =
            ImageSteerRequest(
                turn,
                RunningTarget.capture(session),
                session.input,
                session.draftAttachments,
                turn.native?.connection,
                location,
                session.accessRevision,
                DeviceNetwork.state.value.epoch,
            )
    }
}

internal class NativeComposerActions(
    val owner: SessionActionOwner,
    val access: TaskAccess,
    val state: ChatState,
    val uploadOwner: NativeUploadOwner,
    val store: ComposerAttachmentStore,
    val controller: SprintWorkspaceController,
    val wave: Wave2WorkspaceController,
    val onUnauthorized: (Int) -> Unit,
    val reviewAvailable: () -> Boolean,
    val followReplacement: () -> Unit,
    private val features: () -> HermesFeatures,
    val refreshHistory: () -> Unit = {},
) {
    val session get() = owner.session
    val supported get() = features()

    fun canSteer(request: ImageSteerRequest): Boolean {
        val target = request.target ?: return false
        val connection = request.connection ?: return false
        val location = request.location ?: return false
        return state.current === session &&
            access.actionable(location) === session &&
            request.route == access.routeEpoch &&
            access.canReachTarget(location, "session.steer") &&
            owner.allowed() &&
            supported.mediaInput &&
            request.sameDraft(session) &&
            !session.queue.paused &&
            target.matches(session, request.turn, connection)
    }

    fun steer(request: ImageSteerRequest) {
        val turn = request.turn
        val target = request.target ?: return
        val connection = request.connection ?: return
        val native = turn.native ?: return
        if (native.steering || session.queue.steering != null || !canSteer(request)) return

        val item = QueuedPrompt(Api.newIdempotencyKey(), request.caption, request.files)
        // During upload only the editor owns the draft. At dispatch the transfer becomes its sole owner.
        val transfer = SteeringPrompt(item, null, keptDraft = true)
        if (!session.saveComposer(session.queue.copy(steering = transfer))) return
        val afterRow = session.messages.maxOfOrNull { it.serverId ?: 0L }
        val auth = state.authGeneration
        val text = item.text.trim()
        native.steering = true
        state.appScope.launch {
            fun valid() = session.queue.steering === transfer && canSteer(request)
            val dispatched = transfer.copy(keptDraft = false)
            var submitted = false
            var status = SteerDelivery.Unknown
            var uploadIdentity: String? = null
            var hint: String? = null
            try {
                val staged =
                    connection.stageExplicitImages(
                        uploadOwner,
                        target.sessionId,
                        item.attachments,
                        store::read,
                        ::valid,
                    )
                uploadIdentity = staged.uploadDigest()
                val response =
                    connection.steerImages(uploadOwner, target, text, staged) {
                        if (!valid()) throw NativeAttachmentInvalid("当前任务或草稿已变化，图片未发送")
                        if (!session.saveComposer(
                                session.queue.copy(steering = dispatched),
                                "",
                                emptyList(),
                            )
                        ) {
                            throw NativeAttachmentInvalid("无法保留插话记录，图片未发送")
                        }
                        submitted = true
                    }
                status = response.steerDelivery(target, text)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                status = if (submitted) error.steerResult() else SteerDelivery.Rejected
                hint =
                    when {
                        error is NativeAttachmentInvalid -> error.message
                        error is ApiException && error.httpCode == 401 ->
                            owner.errorMessage(
                                error,
                                submitted,
                            )
                        !submitted -> "未能完成上传或原任务已结束，图片未作为插话发送"
                        status == SteerDelivery.Rejected -> "当前任务不接受图片插话，可核对后选择排队"
                        else -> "插话结果未确认，请先核对原任务"
                    }
            } finally {
                native.steering = false
                if (state.logged &&
                    state.authGeneration == auth &&
                    state.sessions[session.key] === session &&
                    session.accessRevision == request.accessRevision &&
                    session.botProfile == target.profile &&
                    session.sessionId == target.sessionId &&
                    session.queue.steering === (if (submitted) dispatched else transfer)
                ) {
                    // A late response cannot clear the next editor, append to another turn, or release the queue.
                    if (submitted &&
                        (
                            request.route != access.routeEpoch ||
                                access.actionable(request.location) !== session ||
                                !owner.retainsAccess() ||
                                !target.matches(session, turn, connection)
                        )
                    ) {
                        status = SteerDelivery.Unknown
                    }
                    val delivered = status == SteerDelivery.Accepted
                    val unchanged =
                        session.input.isEmpty() &&
                            session.draftAttachments.isEmpty() &&
                            !session.queue.hasSources
                    val restore = submitted && status == SteerDelivery.Rejected && unchanged
                    val cleared = session.queue.copy(steering = null)
                    val resolved =
                        when {
                            !submitted || delivered || restore -> cleared
                            else ->
                                cleared.holdForReview(
                                    item.copy(
                                        uncertain =
                                            status == SteerDelivery.Unknown,
                                    ),
                                )
                        }
                    val saved =
                        session.saveComposer(
                            resolved,
                            if (restore) request.input else session.input,
                            if (restore) item.attachments else session.draftAttachments,
                        )
                    if (!saved) {
                        session.queueNotice =
                            if (delivered) "插话已接收，草稿未能清除，请勿重发" else "无法保存状态，请先核对原任务"
                    } else if (submitted && status == SteerDelivery.Unknown) {
                        session.feedback.report(
                            SessionIssue.Interjection,
                            "图片插话可能已送达，请点待核对卡片查看原稿",
                            item.id,
                        )
                    } else if (!delivered) {
                        session.queueNotice = hint ?: if (status == SteerDelivery.Rejected) {
                            "图片插话被拒绝，原稿已保留，可选择排队"
                        } else {
                            "图片插话结果未确认，原稿已保留，请先核对"
                        }
                    } else if (owner.retainsAccess()) {
                        controller.rememberSentAttachments(
                            session.key,
                            item.attachments,
                            store,
                            target.profile,
                        )
                        val now = System.currentTimeMillis()
                        session.localMessageActivityAt = now
                        session.messages = session.messages +
                            ChatMsg(
                                "user",
                                listOfNotNull(
                                    text
                                        .takeIf {
                                            it.isNotEmpty()
                                        }?.let { Part.Text(it) },
                                    Part.Note(INTERJECT_LABEL),
                                ),
                                sentAt = now,
                                localInterjectionOf = target.admission.id,
                                interjectionAfterRow = afterRow,
                                inputFilesDigest = uploadIdentity,
                                hasHiddenOriginalAttachments = true,
                                attachmentIds = item.attachments.map { it.id },
                                attachmentNames = item.attachments.map { it.name },
                            )
                        if (session.live === turn) session.reconcileLiveInput()
                        session.queueNotice = if (unchanged) "本轮已接收图片插话" else "本轮已接收图片插话，修改过的草稿已保留"
                    }
                }
            }
        }
    }
}

internal fun isNativeComposerTargetCurrent(
    state: ChatState,
    session: SessionState,
    isSessionDenied: (SessionState) -> Boolean,
): Boolean = state.current === session && !isSessionDenied(session)

@Composable
internal fun rememberComposerActions(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    navigation: MobileNavigation,
    attachmentIntake: AttachmentIntake,
    turnCommands: RootTurnCommands,
    canReview: () -> Boolean,
): NativeComposerActions? {
    val session = target.session
    val profile = target.profile
    val lockedTarget = target
    val latestGroups by rememberUpdatedState(port.groups)
    val latestNavigation by rememberUpdatedState(navigation)
    val latestAttachmentIntake by rememberUpdatedState(attachmentIntake)
    val canUseReview by rememberUpdatedState(canReview)
    val latestFeatures by rememberUpdatedState(port.wave2.hermesFeatures(port.api))
    val latestMinimal by rememberUpdatedState(target.minimal)
    if (!lockedTarget.canEnableNativeActions || profile == null) return null
    val identity = port.dashboardAccount?.storage?.identity ?: port.accountKey
    return remember(
        port,
        port.sprint,
        port.taskAccess,
        port.wave2,
        session,
        profile,
        port.state,
        lockedTarget.capturedAuth,
        session.sessionId,
        lockedTarget.sessionBotProfile,
        lockedTarget.composerSlot,
        lockedTarget.roomSlot,
        lockedTarget.room?.key,
        lockedTarget.accessRevision,
        identity,
        turnCommands,
        port.sprint.captureSessionEpoch(session.key),
        port.sprint.captureProfileEpoch(profile),
    ) {
        val owner =
            SessionActionOwner(
                port.sprint,
                session,
                profile,
                lockedTarget.capturedAuth,
                port.prefs,
                port::onUnauthorized,
            ) {
                lockedTarget.isLockedTargetCurrent(latestGroups) &&
                    !latestMinimal &&
                    isPrivateAuthorityContract(port.chatContracts[profile]) &&
                    lockedTarget.canRunNativeComposerActionNow(
                        state = port.state,
                        sprint = port.sprint,
                        navigation = latestNavigation,
                        attachmentIntake = latestAttachmentIntake,
                        groups = latestGroups,
                    )
            }
        NativeComposerActions(
            owner,
            port.taskAccess,
            port.state,
            NativeUploadOwner(identity, profile),
            port.attachmentStore,
            port.sprint,
            port.wave2,
            port::onUnauthorized,
            { owner.allowed() && canUseReview() },
            {
                if (owner.allowed()) {
                    port.historyLoader.requestSessionHistory(session, force = true)
                    turnCommands.observeDirectorySession(session)
                }
            },
            features = { latestFeatures },
            refreshHistory = {
                if (owner.allowed()) {
                    port.historyLoader.requestSessionHistory(session, force = true)
                }
            },
        )
    }
}
