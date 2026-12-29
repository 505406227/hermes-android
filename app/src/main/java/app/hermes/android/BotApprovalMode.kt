package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal enum class BotApprovalMode(
    val wire: String,
    val label: String,
) {
    Manual("manual", "人工审批"),
    Smart("smart", "智能审批"),
    Off("off", "跳过常规审批"),
}

internal fun BotApprovalMode.riskWarning(multiple: Boolean = false): String? =
    when (this) {
        BotApprovalMode.Manual -> null
        BotApprovalMode.Smart ->
            if (multiple) {
                "这些 Bot 的低风险操作将自动获批。设备权限和服务器限制仍生效。"
            } else {
                "低风险操作将自动获批。设备权限和服务器限制仍生效。"
            }
        BotApprovalMode.Off ->
            if (multiple) {
                "这些 Bot 将跳过常规审批，部分操作会直接执行。设备权限和服务器限制仍生效。"
            } else {
                "将跳过此 Bot 的常规审批，部分操作会直接执行。设备权限和服务器限制仍生效。"
            }
    }

internal suspend fun readBotApprovalMode(call: GroupRpc): BotApprovalMode {
    val result = call("config.get", JSONObject().put("key", "approvals.mode"))
    return BotApprovalMode.entries.firstOrNull { it.wire == result.opt("value") }
        ?: throw BotProfileProblem("未能读取此 Bot 的审批模式")
}

internal suspend fun writeBotApprovalMode(
    desired: BotApprovalMode,
    call: GroupRpc,
): BotApprovalMode =
    confirmedApprovalChange(desired, { readBotApprovalMode(call) }) {
        call("config.set", JSONObject().put("key", "approvals.mode").put("value", desired.wire))
    }

/** A lost response can follow a successful save. Read the actual setting without repeating the write. */
private suspend fun <T> confirmedApprovalChange(
    desired: T,
    read: suspend () -> T,
    write: suspend () -> Unit,
): T {
    val failure =
        try {
            write()
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            error
        }
    val actual = read()
    if (actual != desired) throw failure ?: BotProfileProblem("回读结果与选择不同，请刷新后核对")
    return actual
}
