package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal val SessionActionOwner.sideReceiptKey get() = key("side-images")

internal fun NativeComposerActions.permits(draft: SideImageDraft, selection: SelectedImages): Boolean {
    if (!owner.allowed() || state.current !== session || !supported.mediaInput || session.replacement.writing ||
        !draft.matches(session) || !selection.belongsTo(draft.files)
    ) return false
    return !selection.destination.slash || reviewAvailable() && session.live == null && session.queue.entries.isEmpty()
}

/** Only the selected items can leave the editor, and only on an explicit owner receipt.
 * Missing task ids and missing slash usage reports remain ambiguous across process restarts. */
internal class SideImageDelivery(
    private val context: NativeComposerActions,
    private val draft: SideImageDraft,
    private val selection: SelectedImages,
) {
    private val owner = context.owner
    private val session = owner.session
    private val token = Api.newIdempotencyKey()
    private var submitted = false
    private val destination = selection.destination

    private fun valid() = session.sideImageDispatch == token && context.permits(draft, selection)

    fun start(): Boolean {
        if (session.sideImageDispatch != null || owner.prefs.contains(owner.sideReceiptKey) ||
            !context.permits(draft, selection)
        ) return false
        session.sideImageDispatch = token
        session.sideImageOutcome = null
        owner.prefs.edit().putString(owner.key("side-note"), draft.remember(selection)).apply()
        val auth = context.state.authGeneration
        when (destination) {
            ImageDestination.Question ->
                context.controller.sendBtw(session, owner.profile, selection.text, auth, context.onUnauthorized, this)
            ImageDestination.Background ->
                context.wave.sendBackgroundPrompt(session, owner.profile, selection.text, auth, context.onUnauthorized, this)
            ImageDestination.Review, ImageDestination.Refine -> context.state.appScope.launch {
                try {
                    owner.attached(write = true) { connection, attached ->
                        if (attached.queueHeld || attached.snapshot.opt("running") == true ||
                            attached.snapshot.optJSONArray("pending")?.length() != 0
                        ) throw NativeAttachmentInvalid("当前会话有未完成的任务，原稿已保留")
                        submit(connection, destination, attached.sessionId, selection.text, owner::verify)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (error is ApiException && error.httpCode == 401) owner.errorMessage(error, submitted)
                    if (owner.retainsAccess() && session.sideImageDispatch == token && !submitted) {
                        session.sideImageOutcome = if (error is NativeAttachmentInvalid) error.message else "未能完成准备，原稿已保留"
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
        to: ImageDestination,
        sessionId: String,
        text: String,
        beforeSend: () -> Unit,
    ): JSONObject {
        if (to != destination || sessionId != owner.id || text != selection.text || !valid() || submitted) {
            throw NativeAttachmentInvalid("任务目标已变化，原稿已保留")
        }
        val result = try {
            connection.sendSelectedImages(
                context.uploadOwner, sessionId, selection, context.store::read, ::valid,
                prepare = {
                    if (!valid() || owner.prefs.contains(owner.sideReceiptKey) ||
                        !owner.prefs.edit().putString(owner.sideReceiptKey, token).commit()
                    ) throw NativeAttachmentInvalid("请先核对上次操作，原稿已保留")
                },
                beforeSend = {
                    beforeSend()
                    owner.verify()
                    if (submitted || !valid() || owner.prefs.getString(owner.sideReceiptKey, null) != token) {
                        throw NativeAttachmentInvalid("状态已变化，未提交")
                    }
                    submitted = true
                },
            )
        } catch (error: NativeGatewayRpcException) {
            if (error.code in setOf(4003, -32601, -32602) || error.reason in setOf(
                    "invalid_params", "permission_denied", "command_unavailable", "unknown_method", "unsupported_control",
                )
            ) {
                clearReceipt()
                if (owner.retainsAccess()) session.sideImageOutcome = "服务未接受这项操作，原稿已保留"
            }
            throw error
        }
        if (!owner.retainsAccess() || session.sideImageDispatch != token) return result
        val used = selection.acknowledged(result)
        val note = if (to.slash) sanitizeBtwResponse(result.nativeText("output"), null).first
            ?.takeIf { it.isNotBlank() }?.take(500) else null
        val saved = used != true || session.saveComposer(
            session.queue, session.input, session.draftAttachments - selection.chosen.toSet(),
        )
        if (used != null && saved) clearReceipt()
        if (used == true && saved) owner.prefs.edit().remove(owner.key("side-note")).apply()
        session.sideImageOutcome = when {
            !saved -> "服务已接收图片，但未能更新草稿，请勿重发"
            used == false -> listOfNotNull("${to.label}未使用图片，原稿已保留", note).joinToString("\n")
            used == true && to.slash -> listOfNotNull("${to.label}已取用所选图片", note).joinToString("\n")
            used == true -> "${to.label}已接收 ${selection.chosen.size} 张图片，文字草稿已保留"
            else -> "未能确认图片是否被取用，原稿已保留"
        }
        // The task is detached. Its ordinary card/correlator keeps waiting for completion independently.
        finish()
        return result
    }

    private fun clearReceipt() {
        if (owner.prefs.getString(owner.sideReceiptKey, null) == token) {
            owner.prefs.edit().remove(owner.sideReceiptKey).apply()
        }
    }

    fun finish() {
        if (session.sideImageDispatch != token) return
        if (!submitted) clearReceipt()
        if (owner.retainsAccess() && session.sideImageOutcome == null) {
            session.sideImageOutcome = if (submitted) "结果未知，图片保留，请先核对原会话" else "图片没有提交，原稿已保留"
        }
        session.sideImageDispatch = null
    }
}
