package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationNoticeTest {
    @Test
    fun rejectionCodesAreForRoutingOnly() {
        for (code in listOf(400, 401, 403, 404, 409, 413, 422, 429, 500, 503)) {
            val problem = gatewayHttpError(code)
            assertEquals(code, problem.httpCode)
            for (text in listOf(
                problem.message.orEmpty(),
                httpMessage(code),
                NativeGatewayRpcException(code, "raw_error").message.orEmpty(),
            )) {
                check(text.isNotBlank() && listOf("网关", "HTTP", "raw_error", code.toString()).none { it in text })
            }
        }
    }

    @Test
    fun aCachedInterruptionKeepsItsSpecificActionWithoutDisplayingUntrustedFailureText() {
        fun row(body: String) = JSONObject().put("role", "assistant").put("content", body).put("display_kind", "failed_turn")
        val messages =
            listOf(
                "Your request was not processed. Send it again if you still want me to carry it out." to "Hermes 未完成这次请求。请先核对记录。",
                "This turn did not complete. Some actions may already have run; verify their effects before resending." to
                    "任务中断，部分操作可能已完成",
                "HTTP 429" to "模型正忙，请稍后再试",
                "model_not_found" to "请换一个模型",
                "Operation interrupted: waiting for the provider to recover" to PROVIDER_WAIT_INTERRUPTED,
            )
        for ((wire, expected) in messages) {
            val current = readHistoryRows(JSONArray().put(row(wire))).single()
            assertEquals(expected, current.content)
            val cached = readHistoryRows(JSONArray().put(current.previewRow()), fromPreview = true)
            assertEquals(expected, mapHistory(cached).single().plainText)
        }
        val invalid = row("Hermes 未完成这次请求。请先核对记录。 internal-service-err")
        assertEquals("这次没能完成回复", readHistoryRows(JSONArray().put(invalid), fromPreview = true).single().content)
    }

    @Test
    fun onlyFailuresAreReworded() {
        val warning = "⚠️ This chat cannot continue.\n\nDetails: launch_credentials_unavailable (model.api_key: changed)"
        assertEquals("模型账号已变更，请新建对话", transcriptNotice(warning))
        assertNull(transcriptNotice("示例\n$warning"))
        assertNull(transcriptNotice("HTTP 429 和 401 的区别"))
        assertEquals("这次没能完成回复", transcriptNotice("internal-service-err", "failed_turn"))
        assertEquals("模型正忙，请稍后再试", conversationFailure("HTTP 429"))
        assertEquals("暂时无法读取历史消息", historyErrorMessage(500, "broken"))
    }
}
