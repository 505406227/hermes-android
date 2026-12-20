package app.hermes.android

internal enum class GroupMessageDelivery(
    val label: String,
) {
    NotSent("群消息未发送"),
    Unconfirmed("群消息待确认"),
    Accepted("群消息已送达"),
}

/** A saved create or upload may need resuming even when no message was submitted. */
internal val HostedGroupIntent.delivery: GroupMessageDelivery
    get() =
        when {
            accepted -> GroupMessageDelivery.Accepted
            payload != null -> GroupMessageDelivery.Unconfirmed
            else -> GroupMessageDelivery.NotSent
        }

/** Only client-authored explanations may reach the persistent warning. */
internal class GroupSendBlocked(
    val explanation: String,
) : IllegalStateException()

/** Tracks the message frame only. A rejection of a retry cannot disprove an earlier submission. */
internal class GroupSendAttempt(
    previous: HostedGroupIntent? = null,
) {
    private val expected = previous?.id
    private val original = previous?.delivery ?: GroupMessageDelivery.NotSent
    var delivery = original
        private set

    fun verifyPrevious(previous: HostedGroupIntent?) {
        if (previous?.id != expected) throw GroupSendBlocked("请先核对上一条群消息")
    }

    fun written() {
        if (delivery != GroupMessageDelivery.Accepted) delivery = GroupMessageDelivery.Unconfirmed
    }

    fun confirmed() {
        delivery = GroupMessageDelivery.Accepted
    }

    suspend fun send(
        intent: HostedGroupIntent,
        call: GroupRpc,
    ) {
        try {
            sendGroupPayload(intent, call)
            confirmed()
        } catch (failure: NativeGatewayRpcException) {
            if (failure.groupNotAdmitted) delivery = original
            throw failure
        }
    }

    fun notice(
        error: Exception,
        files: List<ComposerAttachment>,
    ): String {
        when (delivery) {
            GroupMessageDelivery.Accepted -> return "群消息已送达，请核对本机草稿，避免重复发送"
            GroupMessageDelivery.Unconfirmed -> return "群消息送达情况待确认，请先查看群消息"
            GroupMessageDelivery.NotSent -> Unit
        }
        val detail =
            groupAttachmentError(files) ?: when {
                error is GroupSendBlocked -> error.explanation
                error.groupAccessLost(roomQuery = true) -> "请检查群聊权限"
                error is NativeGatewayRpcException && error.groupNotAdmitted -> "服务器未受理，请检查群聊状态"
                error is NativeGatewayRpcException && error.reason == "method_not_found" -> "当前服务器不支持此操作"
                error is ApiException -> "请检查连接和群聊权限"
                error is IllegalArgumentException -> "请检查群成员、消息长度和附件"
                else -> "请检查群聊状态、权限和本机存储"
            }
        return "群消息未发送，$detail"
    }
}
