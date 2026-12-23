package app.hermes.android

import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import app.hermes.android.designsystem.HermesTheme
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Rule
import org.junit.Test

class BatchReviewDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun icons(window: Window): Pair<Boolean, Boolean> {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        return bars.isAppearanceLightStatusBars to bars.isAppearanceLightNavigationBars
    }

    @Test fun workspaceBarsFollowTheDialogSurfaceAndDoNotChangeTheActivity() {
        val dark = mutableStateOf(false)
        val shown = mutableStateOf(false)
        lateinit var host: Window
        lateinit var dialog: Window
        lateinit var original: Pair<Boolean, Boolean>
        ui.setContent {
            val activity = requireNotNull(LocalActivity.current)
            SideEffect { host = activity.window }
            HermesTheme(darkTheme = dark.value) {
                if (shown.value) WorkspaceDialog(onClose = { shown.value = false }) {
                    val view = LocalView.current
                    SideEffect { dialog = (view.parent as DialogWindowProvider).window }
                    Text("当前核对")
                }
            }
        }
        ui.runOnIdle {
            original = icons(host)
            shown.value = true
        }
        for (mode in listOf(false, true, false)) {
            ui.runOnIdle { dark.value = mode }
            ui.onNodeWithText("当前核对").assertIsDisplayed()
            ui.runOnIdle {
                assertNotSame(host, dialog)
                assertEquals(!mode to !mode, icons(dialog))
                assertEquals(original, icons(host))
            }
        }
        ui.runOnIdle { shown.value = false }
        ui.onNodeWithText("当前核对").assertDoesNotExist()
        ui.runOnIdle { assertEquals(original, icons(host)) }
    }

    private fun showBatch(first: String, other: String): List<String> {
        val base = "https://batch.invalid/".toHttpUrl()
        val paths = CopyOnWriteArrayList<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            verifyNativeWriteGuard(request)
            paths += request.method + " " + request.url.encodedPath
            val reply = JSONObject().put("runtime_generation", 3).put("runtime_revision", 8)
            if (request.url.encodedPath.endsWith("/mutation-snapshot")) {
                reply.put("session_id", "selected").put("exists", true)
            } else {
                reply.put("profile", "alpha").put("source", "cli").put("id", "selected")
                    .put("pinned", false).put("archived", false).put("unread", true)
            }
            Response.Builder().request(request).message("").code(200).protocol(Protocol.HTTP_1_1)
                .body(reply.toString().toResponseBody()).build()
        }.build()
        val gateway = NativeGateway(base, http) { "fixture" }
        val client = SessionControlClient(base, http, gateway, "fixture", GatewayCapabilityCache(), SessionWriteCoordinator())
        val access = SessionBatchAccess(
            controller = client,
            owner = { TaskOwner("https://batch.invalid", "fixture", 1, 1L, it, 3L, 0L to 0L) },
            retains = { _, _ -> true }, blocked = { _, _, _, _ -> null }, route = { 3L },
            permitted = { _, _, _ -> true }, changed = { error("unexpected write") },
            deleted = { _, _ -> error("unexpected delete") }, unauthorized = { error("unexpected expiry") },
        )
        fun entry(id: String, label: String): DirectorySession {
            val key = profileSessionKey("alpha", id)
            return DirectorySession(key, setOf(key), label, 0L, false, source = "cli")
        }
        val rows = listOf(entry("selected", first), entry("other", other))
        ui.setContent {
            HermesTheme(darkTheme = false) {
                SessionBatchScreen(access, directory = rows, onClose = {})
            }
        }
        return paths
    }

    private fun reveal(label: String) {
        ui.onNodeWithTag("session-batch-list").performScrollToNode(hasText(label))
    }

    private fun review(paths: List<String>, label: String) {
        reveal(label)
        ui.onNodeWithText(label).performScrollTo().performClick()
        reveal("归档")
        ui.onNodeWithText("归档").performScrollTo().performClick()
        ui.waitUntil(5_000L) { paths.size == 2 }
        ui.waitUntil(5_000L) {
            runCatching { ui.onNodeWithText("确认归档（1 条）").assertIsEnabled() }.isSuccess
        }
    }

    @Test fun sameBotMatchingTitlesShowTheirExactIdsAndExpandForReviewWithoutWriting() {
        val title = "设备维护记录和后续安排\n".repeat(6) + "最后一个标题片段"
        val paths = showBatch(title, title)
        reveal("对话编号 other")
        ui.onNodeWithText("对话编号 other").performScrollTo().assertIsDisplayed()
        review(paths, "对话编号 selected")
        reveal("对话编号 selected")
        ui.onNodeWithText("对话编号 selected").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("对话编号 other").assertDoesNotExist()
        fun layout(): TextLayoutResult {
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(title, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single()
        }
        assertEquals(true, layout().hasVisualOverflow)
        ui.onNodeWithText("查看完整标题").performScrollTo().performClick()
        assertEquals(false, layout().hasVisualOverflow)
        ui.onNodeWithText("收起标题").performScrollTo().performClick()
        assertEquals(true, layout().hasVisualOverflow)
        assertEquals(listOf("GET /api/sessions/selected/mutation-snapshot", "GET /api/sessions/selected"), paths)
    }

    @Test fun reviewShowsOnlyChosenRowsAndReturningPreservesTheSelectionWithoutAnyWrite() {
        val paths = showBatch("选中对象", "无关对象")
        review(paths, "选中对象")
        reveal("本次核对 1 条 · 待确认 1 条")
        ui.onNodeWithText("本次核对 1 条 · 待确认 1 条").performScrollTo().assertIsDisplayed()
        reveal("选中对象")
        ui.onNodeWithText("选中对象").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("无关对象").assertDoesNotExist()
        ui.onNodeWithText("重新选择").performClick()
        reveal("无关对象")
        ui.onNodeWithText("无关对象").performScrollTo().assertIsDisplayed()
        reveal("已选 1 · 已完成 0")
        ui.onNodeWithText("已选 1 · 已完成 0").performScrollTo().assertIsDisplayed()
        reveal("清空选择")
        ui.onNodeWithText("清空选择").performScrollTo().performClick()
        ui.onNodeWithText("归档").performScrollTo().assertIsNotEnabled()
        assertEquals(
            listOf("GET /api/sessions/selected/mutation-snapshot", "GET /api/sessions/selected"), paths.toList(),
        )
    }
}
