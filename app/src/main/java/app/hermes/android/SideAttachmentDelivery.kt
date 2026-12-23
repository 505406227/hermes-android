package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal val SessionActionOwner.sideReceiptKey get() = key("side-images")

internal fun NativeComposerActions.sendSideText(destination: SideDestination) {
    val draft = SideAttachmentDraft.capture(session, destination)
    val request = SelectedSideFiles(destination, draft.prompt, emptyList())
    val issue =
        when {
            request.plainIssue() != null -> request.plainIssue()
            owner.prefs.contains(owner.sideReceiptKey) -> "上次操作的结果未确认，请先核对"
            session.draftAttachments.isNotEmpty() -> "请先核对要使用的附件，原稿已保留"
            !session.saveComposer(session.queue) -> "无法保存原稿，未发送"
            !SideAttachmentDelivery(this, draft, request).start() -> "任务或权限已变化，原稿已保留"
            else -> null
        }
    if (issue != null) session.queueNotice = issue
}

internal suspend fun NativeGatewayConnection.sendSideText(
    owner: NativeUploadOwner,
    sessionId: String,
    request: SelectedSideFiles,
    prepare: () -> Unit,
    beforeSend: () -> Unit,
): JSONObject {
    val binding = subscription
    if (contract != NativeChatContract.SessionAuthority ||
        !allowSessionControl ||
        request.plainIssue() != null ||
        binding?.sessionId != sessionId ||
        binding.replayEpoch.isBlank()
    ) {
        throw NativeAttachmentInvalid("当前会话无法提交这条说明，原稿已保留")
    }
    verifyUploadOwner(owner)
    prepare()
    return call(
        request.destination.method,
        JSONObject().put("session_id", sessionId).put("text", request.text),
    ) {
        if (subscription != binding) throw NativeAttachmentInvalid("会话已变化，未提交")
        verifyUploadOwner(owner)
        beforeSend()
    }.also { it.requireSideOwner(sessionId, owner, binding.replayEpoch) }
}

internal fun NativeComposerActions.permits(
    draft: SideAttachmentDraft,
    selection: SelectedSideFiles,
): Boolean {
    if (!owner.allowed() ||
        state.current !== session ||
        !supported.mediaInput ||
        session.replacement.writing ||
        !draft.matches(session) ||
        !selection.belongsTo(draft.files)
    ) {
        return false
    }
    return !selection.destination.slash ||
        reviewAvailable() &&
        session.live == null &&
        session.queue.entries.isEmpty()
}

/** Only the selected items can leave the editor, and only on an explicit owner receipt.
 * Missing task ids and missing slash usage reports remain ambiguous across process restarts. */
internal class SideAttachmentDelivery(
    private val context: NativeComposerActions,
    private val draft: SideAttachmentDraft,
    private val selection: SelectedSideFiles,
) {
    private val owner = context.owner
    private val session = owner.session
    private val token = Api.newIdempotencyKey()
    private var submitted = false
    private val destination = selection.destination
    private val plain = selection.chosen.isEmpty()
    private var attached: NativeAttachment? = null
    val preflightError get() =
        if (session.sideImageDispatch == token &&
            (!submitted || !owner.prefs.contains(owner.sideReceiptKey))
        ) {
            session.sideImageOutcome
        } else {
            null
        }

    private fun permitted() =
        if (plain) {
            owner.allowed() &&
                context.state.current === session &&
                !session.replacement.writing &&
                draft.matches(session) &&
                draft.files.isEmpty() &&
                draft.initial == destination &&
                SideDestination.parse(draft.input) == destination &&
                draft.prompt == selection.text &&
                selection.plainIssue() == null
        } else {
            context.permits(draft, selection)
        }

    private fun valid() = session.sideImageDispatch == token && permitted()

    fun bind(current: NativeAttachment) {
        if (destination.slash ||
            submitted ||
            attached != null ||
            !valid() ||
            current.contract != NativeChatContract.SessionAuthority ||
            current.sessionId != owner.id ||
            current.snapshot.nativeText("replay_epoch").isBlank() ||
            (current.snapshot.nativeInteger("last_sequence") ?: -1) < 0 ||
            context.sideRecords() == null
        ) {
            throw NativeAttachmentInvalid("无法核对任务归属，未提交，原稿已保留")
        }
        attached = current
    }

    fun start(): Boolean {
        if (session.sideImageDispatch != null ||
            owner.prefs.contains(owner.sideReceiptKey) ||
            !permitted()
        ) {
            return false
        }
        session.sideImageDispatch = token
        session.sideImageOutcome = null
        if (!plain) {
            owner.prefs
                .edit()
                .putString(
                    owner.key("side-note"),
                    draft.remember(selection),
                ).apply()
        }
        val auth = context.state.authGeneration
        when (destination) {
            SideDestination.Question ->
                context.controller.sendBtw(
                    session,
                    owner.profile,
                    selection.text,
                    auth,
                    context.onUnauthorized,
                    this,
                )
            SideDestination.Background ->
                context.wave.sendBackgroundPrompt(
                    session,
                    owner.profile,
                    selection.text,
                    auth,
                    context.onUnauthorized,
                    this,
                )
            SideDestination.Review, SideDestination.Refine ->
                context.state.appScope.launch {
                    try {
                        owner.attached(write = true) { connection, attached ->
                            if (attached.queueHeld ||
                                attached.snapshot.opt("running") == true ||
                                attached.snapshot.optJSONArray("pending")?.length() != 0
                            ) {
                                throw NativeAttachmentInvalid("当前会话有未完成的任务，原稿已保留")
                            }
                            submit(
                                connection,
                                destination,
                                attached.sessionId,
                                selection.text,
                                owner::verify,
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (error is ApiException &&
                            error.httpCode == 401
                        ) {
                            owner.errorMessage(error, submitted)
                        }
                        if (owner.retainsAccess() && session.sideImageDispatch == token && !submitted) {
                            session.sideImageOutcome =
                                if (error is NativeAttachmentInvalid) error.message else "未能完成准备，原稿已保留"
                        }
                    } finally {
                        finish()
                    }
                }
        }
        return true
    }

    suspend fun submit(
        connection: NativeGatewayConnection,
        to: SideDestination,
        sessionId: String,
        text: String,
        beforeSend: () -> Unit,
    ): JSONObject {
        if (to != destination ||
            sessionId != owner.id ||
            text != selection.text ||
            !valid() ||
            submitted
        ) {
            throw NativeAttachmentInvalid("任务目标已变化，原稿已保留")
        }

        fun prepare() {
            val epoch = attached?.snapshot?.nativeText("replay_epoch")
            if (!to.slash &&
                (
                    epoch == null ||
                        connection.subscription != NativeGatewaySubscription(sessionId, epoch)
                )
            ) {
                throw NativeAttachmentInvalid("会话已变化，请重新核对")
            }
            if (!valid() ||
                owner.prefs.contains(owner.sideReceiptKey) ||
                !owner.prefs
                    .edit()
                    .putString(owner.sideReceiptKey, token)
                    .commit()
            ) {
                throw NativeAttachmentInvalid("请先核对上次操作，原稿已保留")
            }
        }

        fun dispatch() {
            beforeSend()
            owner.verify()
            if (submitted ||
                !valid() ||
                owner.prefs.getString(owner.sideReceiptKey, null) != token
            ) {
                throw NativeAttachmentInvalid("状态已变化，未提交")
            }
            submitted = true
        }
        val result =
            try {
                if (plain) {
                    connection.sendSideText(
                        context.uploadOwner,
                        sessionId,
                        selection,
                        ::prepare,
                        ::dispatch,
                    )
                } else {
                    connection.sendSideAttachments(
                        context.uploadOwner,
                        sessionId,
                        selection,
                        context.store::read,
                        ::valid,
                        ::prepare,
                        ::dispatch,
                    )
                }
            } catch (error: NativeAttachmentInvalid) {
                if (!submitted &&
                    owner.retainsAccess() &&
                    session.sideImageDispatch == token
                ) {
                    session.sideImageOutcome = error.message
                }
                throw error
            } catch (error: Exception) {
                if (error.definitelyDeclined(NativeWrite.Side)) {
                    clearReceipt()
                    if (owner.retainsAccess() && session.sideImageDispatch == token) {
                        session.sideImageOutcome = "服务未接受这项操作，原稿已保留"
                    }
                }
                throw error
            }
        if (!owner.retainsAccess() || session.sideImageDispatch != token) return result
        if (!to.slash) {
            val task =
                attached?.let {
                    SideTaskReceipt.accepted(context.uploadOwner, it, token, selection, result)
                }
            if (task == null || !rememberTask(task)) {
                session.sideImageOutcome = "未能保存任务编号，请保留原稿并核对任务，勿重复提交"
                throw NativeAttachmentInvalid("无法确认任务记录，原稿已保留")
            }
            finish()
            return result
        }
        val accepted = selection.acknowledged(result)
        val note =
            sanitizeBtwResponse(result.nativeText("output"), null)
                .first
                ?.takeIf {
                    it.isNotBlank()
                }?.take(500)
        val consumed = accepted == true && selection.confirmsMediaUse && valid()
        val saved =
            !consumed ||
                session.saveComposer(
                    session.queue,
                    session.input,
                    session.draftAttachments - selection.chosen.toSet(),
                )
        if (accepted != null && saved) clearReceipt()
        if (accepted == true && saved) {
            owner.prefs
                .edit()
                .remove(owner.key("side-note"))
                .apply()
        }
        session.sideImageOutcome =
            when {
                !saved -> "服务已受理，但未能更新草稿，请勿重发"
                accepted == false -> listOfNotNull("${to.label}未取用所选附件，原稿已保留", note).joinToString("\n")
                consumed -> listOfNotNull("${to.label}已取用所选媒体，文字原稿已保留", note).joinToString("\n")
                accepted == true ->
                    listOfNotNull(
                        "${to.label}已受理，无法逐项确认读取，附件和原稿已保留",
                        note,
                    ).joinToString("\n")
                else -> "未能确认附件是否被取用，原稿已保留"
            }
        finish()
        return result
    }

    // Change the pre-write lock into an accepted record atomically with clearing only this draft.
    private fun rememberTask(task: SideTaskReceipt): Boolean {
        if (owner.prefs.getString(owner.sideReceiptKey, null) != token) return false
        val records = context.sideRecords() ?: return false
        if (records.any {
                it.token == token || it.epoch == task.epoch && it.taskId == task.taskId
            }
        ) {
            return false
        }
        val edit =
            owner.prefs
                .edit()
                .putString(
                    owner.sideHistoryKey,
                    SideTaskReceipt.encode(
                        records + task,
                    ),
                ).remove(owner.sideReceiptKey)
        if (!plain) edit.remove(owner.key("side-note"))
        val clear =
            plain &&
                draft.sameEditor(session) &&
                session.writeComposerCheckpoint(edit, session.queue, "")
        if (!edit.commit()) {
            val restore = owner.prefs.edit().putString(owner.sideReceiptKey, token)
            if (clear) session.writeComposerCheckpoint(restore, session.queue)
            if (!plain) restore.putString(owner.key("side-note"), draft.remember(selection))
            restore.apply()
            return false
        }
        if (clear) session.setSavedComposer(session.queue, "")
        session.sideImageOutcome =
            when {
                !plain -> "${destination.label}已受理，无法逐项确认读取，附件和原稿已保留"
                clear -> "${destination.label}已受理，可在任务记录中核对结果"
                else -> "${destination.label}已受理，当前草稿已保留"
            }
        return true
    }

    fun completed(
        taskId: String,
        result: SideTaskResult,
    ) {
        if (!owner.retainsAccess()) return
        context.recordSideResult(token, taskId, result)
    }

    private fun clearReceipt() {
        if (owner.prefs.getString(owner.sideReceiptKey, null) == token) {
            owner.prefs
                .edit()
                .remove(owner.sideReceiptKey)
                .apply()
        }
    }

    fun finish() {
        if (session.sideImageDispatch != token) return
        if (!submitted) clearReceipt()
        if (owner.retainsAccess() && session.sideImageOutcome == null) {
            session.sideImageOutcome = if (submitted) "结果未知，原稿已保留，请先核对原会话" else "任务没有提交，原稿已保留"
        }
        session.sideImageDispatch = null
    }
}
