package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

class AppUpdateUiTest {
    @get:Rule val ui = createComposeRule()
    private val app: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(app.cacheDir, "check-update-" + UUID.randomUUID())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val data = "only test content".encodeToByteArray()
    private val offered = ClientRelease(
        requireNotNull(StableBuild.from("v1.0.4-36")), data.size.toLong(),
        data.toByteString().sha256().hex(), "更新可在后台准备。\n支持断点续传。",
    )

    @After fun close() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test fun onlyAnAvailableReleaseAddsAQuietShortcutAndItOpensOnDemand() {
        var latest: ClientRelease? = null
        val store = AppUpdateStore(root, { target, _ ->
            Response.Builder().request(Request.Builder().url(target.apkUrl).build())
                .protocol(Protocol.HTTP_1_1).code(200).message("ok").body(data.toResponseBody()).build()
        }) { _, _ -> true }
        val updates = AppUpdates(scope, 35, ReleaseLookup { _, _ -> latest }, store, { false }, {})
        ui.setContent {
            HermesTheme {
                Column {
                    UpdateDot(updates = updates)
                    AppUpdateEntry(updates, home = true)
                }
            }
        }
        ui.onNodeWithTag("update-dot").assertDoesNotExist()
        ui.onNodeWithText("有新版本").assertDoesNotExist()
        latest = offered
        assertTrue(runBlocking { updates.check().await() })
        ui.onNodeWithTag("update-dot").assertIsDisplayed()
        ui.onNodeWithText("立即安装").assertDoesNotExist()
        ui.onNodeWithText("有新版本").performClick()
        ui.onNodeWithText("更新可在后台准备。").assertIsDisplayed()
        ui.onNodeWithText("用流量下载并安装", substring = true).assertIsDisplayed()
        assertFalse(runBlocking { updates.backgroundDownload() })
        assertTrue(runBlocking { updates.request(offered, true).await() })
        ui.onNodeWithText("立即安装").assertIsDisplayed()
        latest = null
        assertTrue(runBlocking { updates.check().await() })
        ui.onNodeWithTag("update-dot").assertDoesNotExist()
        ui.onNodeWithTag("update-sheet").assertDoesNotExist()
    }

    @Test fun manualCheckReportsCurrentOnlyAfterARealCheck() {
        val store = AppUpdateStore(root, { _, _ -> error("no download") }) { _, _ -> false }
        val updates = AppUpdates(scope, 36, ReleaseLookup { _, _ -> null }, store, { false }, {})
        ui.setContent { HermesTheme { AppUpdateEntry(updates, home = false) } }
        ui.onNodeWithText("已是最新版本").assertDoesNotExist()
        ui.onNodeWithText("检查更新").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("已是最新版本").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("已是最新版本").assertIsDisplayed()
        ui.onNodeWithTag("update-sheet").assertDoesNotExist()
    }
}
