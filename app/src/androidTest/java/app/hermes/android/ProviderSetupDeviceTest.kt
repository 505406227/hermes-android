package app.hermes.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Production page and client with an in-process synthetic Hermes response.
 * Requests stop in this application interceptor. Nothing is sent to a provider. */
class ProviderSetupDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val writes = CopyOnWriteArrayList<String>()

    private fun open() {
        val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val path = request.url.encodedPath
                    if (request.method != "GET") writes.add("${request.method} $path")
                    val reply =
                        when (path) {
                            "/api/providers/custom-endpoints" -> """{"ok":true,"endpoints":[]}"""
                            "/api/providers/custom-endpoints/validate" -> """{"ok":true,"reachable":true,"models":["a"]}"""
                            else -> "{}"
                        }
                    Response
                        .Builder()
                        .request(request)
                        .message("OK")
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .body(reply.toResponseBody())
                        .build()
                }.build()
        val client = ProviderManagementClient("https://hermes.example/".toHttpUrl(), transport) { "work" }
        ui.setContent {
            HermesTheme { ProviderManagementScreen(client, profile = "work", onBack = {}) }
        }
    }

    private fun press(label: String) {
        ui
            .onNodeWithText(label)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
    }

    @Test
    fun switchingRegionsClearsTypedKeysAndOAuthDoesNotPostAnything() {
        open()
        ui.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("minimax-cn")
        press("MiniMax")
        ui.onNodeWithTag("catalog-api-key").performScrollTo().performTextReplacement("synthetic")
        press("中国内地 (api.minimax.cn)")
        ui.onNodeWithText("MINIMAX_CN_API_KEY").performScrollTo().assertIsDisplayed()
        press("保存配置")
        ui.onNodeWithText("先输入 MINIMAX_CN_API_KEY。").performScrollTo().assertIsDisplayed()
        press("MiniMax OAuth 账号")
        ui.onNodeWithText("查看账号授权").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("catalog-api-key").assertDoesNotExist()
        ui.onNodeWithText("保存配置").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
    }

    @Test
    fun onlyConfirmingTheFeeCanTestAndDirectoryResultsDoNotClaimInference() {
        open()
        press("兼容接口")
        press("添加兼容接口")
        ui.onNodeWithTag("custom-endpoint-address").performScrollTo().performTextReplacement("https://api.example/v1")
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        press("测试接口")
        ui.onNode(hasText("服务商可能收费", substring = true)).performScrollTo().assertIsDisplayed()
        press("取消测试")
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        press("测试接口")
        press("发送测试")
        val result = hasText("已读到 1 个模型。尚未确认对话可用。")
        ui.waitUntil(10_000) { ui.onAllNodes(result).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(result).performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf("POST /api/providers/custom-endpoints/validate"), writes.toList()) }
    }
}
