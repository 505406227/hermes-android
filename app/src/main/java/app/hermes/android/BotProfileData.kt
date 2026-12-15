package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

private const val BOTS_META = "hermes-bots"

internal data class BotProfileSummary(
    val name: String,
    val displayName: String,
    val title: String,
    val hasAvatar: Boolean,
    val revision: Long?,
    val botMetadata: String?,
) {
    val label: String get() = title.ifBlank { displayName.ifBlank { name } }

    fun titlePayload(value: String): JSONObject {
        val expected = revision ?: throw BotProfileProblem("此网关未提供称呼版本，请刷新资料")
        val values = botMetadata?.let(::JSONObject) ?: JSONObject()
        if (value.isBlank()) values.remove("title") else values.put("title", value.trim())
        return JSONObject()
            .put("ui_meta", JSONObject().put(BOTS_META, values))
            .put("ui_meta_expected_revisions", JSONObject().put(BOTS_META, expected))
    }
}

internal class BotProfileProblem(
    message: String,
) : Exception(message)

internal fun parseBotSummary(
    profile: String,
    roster: JSONObject,
): BotProfileSummary {
    val rows = roster.optJSONArray("profiles") ?: throw BotProfileProblem("无法读取当前 Bot 资料")
    val row =
        (0 until rows.length()).mapNotNull(rows::optJSONObject).singleOrNull { it.opt("name") == profile }
            ?: throw BotProfileProblem("当前 Bot 不在可用名单中")
    val existing = row.optJSONObject("ui_meta")?.opt(BOTS_META)
    val metadata = existing as? JSONObject
    val revisions = row.optJSONObject("ui_meta_revisions")
    val version = revisions?.let { if (it.has(BOTS_META)) it.optLong(BOTS_META, -1L) else 0L }
    return BotProfileSummary(
        profile,
        row.opt("display_name") as? String ?: "",
        metadata?.opt("title") as? String ?: "",
        row.optBoolean("has_avatar"),
        version?.takeIf { it >= 0 && (existing == null || existing == JSONObject.NULL || metadata != null) },
        metadata?.toString(),
    )
}

internal fun botProfileFeedback(
    error: Exception,
    writing: Boolean = false,
): String =
    when (error) {
        is CancellationException -> throw error
        is BotProfileProblem -> error.message.orEmpty()
        is NativeGatewayRpcException ->
            when {
                error.code == -32601 || error.reason == "unknown_method" -> "服务器未提供此 Bot 资料操作"
                error.reason in setOf("profile_mismatch", "profile_not_found") -> "服务器无法确认所选 Bot"
                error.reason == "permission_denied" || error.code == 4003 -> "当前账号无权访问此 Bot"
                writing -> "保存结果未确认，请刷新核对"
                else -> "网关暂时无法读取此 Bot 的资料，请稍后重试"
            }
        is ApiException ->
            when {
                error.httpCode == 401 -> LOGIN_EXPIRED_MESSAGE
                error.httpCode == 403 -> "当前账号无权访问此 Bot"
                error.httpCode in setOf(404, 405) -> "服务器未提供此 Bot 资料接口"
                writing -> "保存结果未确认，请刷新核对"
                else -> "网络或服务器暂不可用，请稍后重试"
            }
        else -> if (writing) "保存结果未确认，请刷新核对" else "读取失败，请重试"
    }
