package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationNoticeTest {
    @Test
    fun rejectionCodesAreForRoutingOnly() {
        for (code in listOf(400, 401, 403, 404, 409, 413, 422, 429, 500, 503)) {
            val problem = gatewayHttpError(code)
            assertEquals(code, problem.httpCode)
            for (text in listOf(problem.message.orEmpty(), httpMessage(code), NativeGatewayRpcException(code, "raw_error").message.orEmpty())) {
                check(text.isNotBlank() && listOf("网关", "HTTP", "raw_error", code.toString()).none { it in text })
            }
        }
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
