package app.hermes.android

import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import app.hermes.android.designsystem.HermesTheme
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
import java.util.concurrent.CopyOnWriteArrayList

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
                if (shown.value) {
                    WorkspaceDialog(onClose = { shown.value = false }) {
                        val view = LocalView.current
                        SideEffect { dialog = (view.parent as DialogWindowProvider).window }
                        Text("当前核对")
                    }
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

    private fun showBatch(
        first: String,
        other: String,
    ): List<String> {
        val base = "https://batch.invalid/".toHttpUrl()
        val paths = CopyOnWriteArrayList<String>()
        val http =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    verifyNativeWriteGuard(request)
                    paths += request.method + " " + request.url.encodedPath
                    val reply = JSONObject().put("runtime_generation", 3).put("runtime_revision", 8)
                    if (request.url.encodedPath.endsWith("/mutation-snapshot")) {
                        reply.put("session_id", "selected").put("exists", true)
                    } else {
                        reply
                            .put("profile", "alpha")
                            .put("source", "cli")
                            .put("id", "selected")
                            .put("pinned", false)
                            .put("archived", false)
                            .put("unread", true)
                    }
                    Response
                        .Builder()
                        .request(request)
                        .message("")
                        .code(200)
                        .protocol(Protocol.HTTP_1_1)
                        .body(reply.toString().toResponseBody())
                        .build()
                }.build()
        val gateway = NativeGateway(base, http) { "fixture" }
        val client = SessionControlClient(base, http, gateway, "fixture", GatewayCapabilityCache(), SessionWriteCoordinator())
        val access =
            SessionBatchAccess(
                controller = client,
                owner = { TaskOwner("https://batch.invalid", "fixture", 1, 1L, it, 3L, 0L to 0L) },
                retains = { _, _ -> true },
                blocked = { _, _, _, _ -> null },
                route = { 3L },
                permitted = { _, _, _ -> true },
                changed = { error("unexpected write") },
                deleted = { _, _ -> error("unexpected delete") },
                unauthorized = { error("unexpected expiry") },
            )

        fun entry(
            id: String,
            label: String,
        ): DirectorySession {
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

    private fun review(
        paths: List<String>,
        label: String,
    ) {
        reveal(label)
        ui.onNodeWithText(label).performScrollTo().performClick()
        ui.onNodeWithText("归档").assertIsDisplayed().performClick()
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
            ui
                .onNodeWithText(title, useUnmergedTree = true)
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
        ui.onNodeWithText("归档").assertDoesNotExist()
        reveal("已选 0 · 已完成 0")
        ui.onNodeWithText("已选 0 · 已完成 0").performScrollTo().assertIsDisplayed()
        assertEquals(
            listOf("GET /api/sessions/selected/mutation-snapshot", "GET /api/sessions/selected"),
            paths.toList(),
        )
    }

    @Test fun beforeSelectionPrioritizesListAndFiltersWithoutDisabledActionPills() {
        val base = "https://batch.invalid/".toHttpUrl()
        val paths = CopyOnWriteArrayList<String>()
        val http =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    paths += chain.request().method + " " + chain.request().url.encodedPath
                    error("unexpected network request")
                }.build()
        val gateway = NativeGateway(base, http) { "fixture" }
        val client = SessionControlClient(base, http, gateway, "fixture", GatewayCapabilityCache(), SessionWriteCoordinator())
        val access =
            SessionBatchAccess(
                controller = client,
                owner = { TaskOwner("https://batch.invalid", "fixture", 1, 1L, it, 3L, 0L to 0L) },
                retains = { _, _ -> true },
                blocked = { _, _, _, _ -> null },
                route = { 3L },
                permitted = { _, _, _ -> true },
                changed = { error("unexpected write") },
                deleted = { _, _ -> error("unexpected delete") },
                unauthorized = { error("unexpected expiry") },
            )
        val rows =
            listOf(
                DirectorySession(
                    profileSessionKey("alpha", "p1"),
                    setOf(profileSessionKey("alpha", "p1")),
                    "置顶任务",
                    0L,
                    false,
                    pinned = true,
                    source = "cli",
                ),
                DirectorySession(
                    profileSessionKey("alpha", "u1"),
                    setOf(profileSessionKey("alpha", "u1")),
                    "未读任务",
                    0L,
                    false,
                    unread = true,
                    source = "cli",
                ),
            )
        ui.setContent {
            HermesTheme(darkTheme = false) {
                SessionBatchScreen(access, directory = rows, onClose = {})
            }
        }
        for (absent in listOf("归档", "取消归档", "置顶", "标为已读", "核对要删除的对话", "清空选择")) {
            if (absent != "置顶") ui.onNodeWithText(absent).assertDoesNotExist()
        }
        ui.onNodeWithText("全部").assertIsDisplayed()
        ui.onNodeWithText("未读").assertIsDisplayed()
        ui.onNodeWithText("置顶").assertIsDisplayed().performClick()
        reveal("置顶任务")
        ui.onNodeWithText("置顶任务").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("未读任务").assertDoesNotExist()
        ui.onNodeWithText("全部").performClick()
        reveal("未读任务")
        ui.onNodeWithText("未读任务").performScrollTo().assertIsDisplayed()
        assertEquals(emptyList<String>(), paths.toList())
    }

    @Test fun selectingItemShowsBottomBarMoreSheetAndLongIdExpands() {
        val longId = "session_very_long_physical_identifier_0123456789"
        val base = "https://batch.invalid/".toHttpUrl()
        val http = OkHttpClient.Builder().build()
        val gateway = NativeGateway(base, http) { "fixture" }
        val client = SessionControlClient(base, http, gateway, "fixture", GatewayCapabilityCache(), SessionWriteCoordinator())
        val access =
            SessionBatchAccess(
                controller = client,
                owner = { TaskOwner("https://batch.invalid", "fixture", 1, 1L, it, 3L, 0L to 0L) },
                retains = { _, _ -> true },
                blocked = { _, _, _, _ -> null },
                route = { 3L },
                permitted = { _, _, _ -> true },
                changed = { error("unexpected write") },
                deleted = { _, _ -> error("unexpected delete") },
                unauthorized = { error("unexpected expiry") },
            )
        val key = profileSessionKey("alpha", longId)
        val rows = listOf(DirectorySession(key, setOf(key), "常规对话", 0L, false, source = "cli"))
        ui.setContent {
            HermesTheme(darkTheme = false) {
                SessionBatchScreen(access, directory = rows, onClose = {})
            }
        }
        reveal("展开编号")
        ui.onNodeWithText("展开编号").performScrollTo().performClick()
        reveal("对话编号 $longId")
        ui.onNodeWithText("对话编号 $longId").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("收起编号").performScrollTo().performClick()
        ui.onNodeWithText("展开编号").assertIsDisplayed()

        ui.onNodeWithText("常规对话").performScrollTo().performClick()
        ui.onNodeWithText("归档").assertIsDisplayed()
        ui.onNodeWithText("更多").assertIsDisplayed().performClick()
        ui.onNodeWithText("更多操作").assertIsDisplayed()
        ui.onNodeWithText("删除时保留置顶对话").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("核对要删除的对话").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("关闭更多操作").performClick()
        ui.onNodeWithText("更多操作").assertDoesNotExist()
    }

    @Test fun deleteReviewClarifiesProtectionScopeAndDynamicAuthDriftRequiresReverify() {
        val base = "https://batch.invalid/".toHttpUrl()
        val paths = CopyOnWriteArrayList<String>()
        val mayWrite = mutableStateOf(true)
        val http =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    verifyNativeWriteGuard(request)
                    paths += request.method + " " + request.url.encodedPath
                    val reply = JSONObject().put("runtime_generation", 3).put("runtime_revision", 8)
                    if (request.url.encodedPath.endsWith("/mutation-snapshot")) {
                        reply.put("session_id", "selected").put("exists", true)
                    } else {
                        reply
                            .put("profile", "alpha")
                            .put("source", "cli")
                            .put("id", "selected")
                            .put("pinned", false)
                            .put("archived", false)
                            .put("unread", true)
                    }
                    Response
                        .Builder()
                        .request(request)
                        .message("")
                        .code(200)
                        .protocol(Protocol.HTTP_1_1)
                        .body(reply.toString().toResponseBody())
                        .build()
                }.build()
        val gateway = NativeGateway(base, http) { "fixture" }
        val client = SessionControlClient(base, http, gateway, "fixture", GatewayCapabilityCache(), SessionWriteCoordinator())
        val access =
            SessionBatchAccess(
                controller = client,
                owner = { TaskOwner("https://batch.invalid", "fixture", 1, 1L, it, 3L, 0L to 0L) },
                retains = { _, _ -> true },
                blocked = { _, _, _, _ -> null },
                route = { 3L },
                permitted = { _, _, write -> if (write) mayWrite.value else true },
                changed = { error("unexpected write") },
                deleted = { _, _ -> error("unexpected delete") },
                unauthorized = { error("unexpected expiry") },
            )
        val key = profileSessionKey("alpha", "selected")
        val rows = listOf(DirectorySession(key, setOf(key), "待删对话", 0L, false, source = "cli"))
        ui.setContent {
            HermesTheme(darkTheme = false) {
                SessionBatchScreen(access, directory = rows, onClose = {})
            }
        }
        ui.onNodeWithText("待删对话").performScrollTo().performClick()
        ui.onNodeWithText("更多").performClick()
        ui.onNodeWithText("核对要删除的对话").performScrollTo().performClick()
        ui.waitUntil(5_000L) {
            runCatching { ui.onNodeWithText("确认永久删除（1 条）").assertIsEnabled() }.isSuccess
        }
        reveal("置顶保护已开启")
        ui.onNodeWithText("置顶保护已开启").performScrollTo().assertIsDisplayed()
        reveal("删除范围：共 1 条记录（含主会话）")
        ui.onNodeWithText("删除范围：共 1 条记录（含主会话）").performScrollTo().assertIsDisplayed()

        ui.onNodeWithText("核对完整对象").performScrollTo().performClick()
        ui.onNodeWithText("完整对话编号").assertIsDisplayed()
        ui.onNodeWithText("关联记录范围（1）").assertIsDisplayed()
        ui.onNodeWithText("关闭").performClick()

        ui.runOnIdle { mayWrite.value = false }
        reveal("权限或目标已变化")
        ui.onNodeWithText("权限或目标已变化").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("确认永久删除（1 条）").assertIsNotEnabled()

        ui.runOnIdle { mayWrite.value = true }
        ui.onNodeWithText("重新核对").performScrollTo().performClick()
        ui.waitUntil(5_000L) {
            runCatching { ui.onNodeWithText("确认永久删除（1 条）").assertIsEnabled() }.isSuccess
        }
    }

    @Test fun failedReviewItemCanBeRetriedIndependentlyWithoutRequeryingSucceededItem() {
        val base = "https://batch.invalid/".toHttpUrl()
        val paths = CopyOnWriteArrayList<String>()
        var failSecond = true
        val http =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    verifyNativeWriteGuard(request)
                    paths += request.method + " " + request.url.encodedPath
                    val segments = request.url.pathSegments
                    val sid = if (segments.lastOrNull() == "mutation-snapshot") segments[segments.lastIndex - 1] else segments.last()
                    if (sid == "second" && failSecond) {
                        return@addInterceptor Response
                            .Builder()
                            .request(request)
                            .message("error")
                            .code(500)
                            .protocol(Protocol.HTTP_1_1)
                            .body("{}".toResponseBody())
                            .build()
                    }
                    val reply = JSONObject().put("runtime_generation", 3).put("runtime_revision", 8)
                    if (request.url.encodedPath.endsWith("/mutation-snapshot")) {
                        reply.put("session_id", sid).put("exists", true)
                    } else {
                        reply
                            .put("profile", "alpha")
                            .put("source", "cli")
                            .put("id", sid)
                            .put("pinned", false)
                            .put("archived", false)
                            .put("unread", true)
                    }
                    Response
                        .Builder()
                        .request(request)
                        .message("")
                        .code(200)
                        .protocol(Protocol.HTTP_1_1)
                        .body(reply.toString().toResponseBody())
                        .build()
                }.build()
        val gateway = NativeGateway(base, http) { "fixture" }
        val client = SessionControlClient(base, http, gateway, "fixture", GatewayCapabilityCache(), SessionWriteCoordinator())
        val access =
            SessionBatchAccess(
                controller = client,
                owner = { TaskOwner("https://batch.invalid", "fixture", 1, 1L, it, 3L, 0L to 0L) },
                retains = { _, _ -> true },
                blocked = { _, _, _, _ -> null },
                route = { 3L },
                permitted = { _, _, _ -> true },
                changed = { error("unexpected write") },
                deleted = { _, _ -> error("unexpected delete") },
                unauthorized = { error("unexpected expiry") },
            )
        val rows =
            listOf(
                DirectorySession(
                    profileSessionKey("alpha", "first"),
                    setOf(profileSessionKey("alpha", "first")),
                    "第一条",
                    0L,
                    false,
                    source = "cli",
                ),
                DirectorySession(
                    profileSessionKey("alpha", "second"),
                    setOf(profileSessionKey("alpha", "second")),
                    "第二条",
                    0L,
                    false,
                    source = "cli",
                ),
            )
        ui.setContent {
            HermesTheme(darkTheme = false) {
                SessionBatchScreen(access, directory = rows, onClose = {})
            }
        }
        reveal("第一条")
        ui.onNodeWithText("第一条").performScrollTo().performClick()
        reveal("第二条")
        ui.onNodeWithText("第二条").performScrollTo().performClick()
        ui.onNodeWithText("归档").performClick()
        ui.waitUntil(5_000L) {
            runCatching { ui.onNodeWithText("仅重试失败项（1）").assertIsDisplayed() }.isSuccess
        }
        paths.clear()
        failSecond = false
        ui.onNodeWithText("仅重试失败项（1）").performScrollTo().performClick()
        ui.waitUntil(5_000L) {
            runCatching { ui.onNodeWithText("确认归档（1 条）").assertIsEnabled() }.isSuccess
        }
        assertEquals(
            listOf("GET /api/sessions/second/mutation-snapshot", "GET /api/sessions/second"),
            paths.toList(),
        )
    }

    @Test fun deleteReviewCountsOnlyPreparedDeduplicatedAndHidesObjectWhenRevoked() {
        val base = "https://batch.invalid/".toHttpUrl()
        val paths = CopyOnWriteArrayList<String>()
        val canRead = mutableStateOf(true)
        val http =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    verifyNativeWriteGuard(request)
                    paths += request.method + " " + request.url.encodedPath
                    val segments = request.url.pathSegments
                    val sid = if (segments.lastOrNull() == "mutation-snapshot") segments[segments.lastIndex - 1] else segments.last()
                    if (sid == "broken") {
                        return@addInterceptor Response
                            .Builder()
                            .request(request)
                            .message("error")
                            .code(500)
                            .protocol(Protocol.HTTP_1_1)
                            .body("{}".toResponseBody())
                            .build()
                    }
                    val reply = JSONObject().put("runtime_generation", 3).put("runtime_revision", 8)
                    if (request.url.encodedPath.endsWith("/mutation-snapshot")) {
                        reply.put("session_id", sid).put("exists", true)
                    } else {
                        reply
                            .put("profile", "alpha")
                            .put("source", "cli")
                            .put("id", sid)
                            .put("pinned", sid == "pinned")
                            .put("archived", false)
                            .put("unread", true)
                    }
                    Response
                        .Builder()
                        .request(request)
                        .message("")
                        .code(200)
                        .protocol(Protocol.HTTP_1_1)
                        .body(reply.toString().toResponseBody())
                        .build()
                }.build()
        val gateway = NativeGateway(base, http) { "fixture" }
        val client = SessionControlClient(base, http, gateway, "fixture", GatewayCapabilityCache(), SessionWriteCoordinator())
        val access =
            SessionBatchAccess(
                controller = client,
                owner = { TaskOwner("https://batch.invalid", "fixture", 1, 1L, it, 3L, 0L to 0L) },
                retains = { _, _ -> canRead.value },
                blocked = { _, _, _, _ -> null },
                route = { 3L },
                permitted = { _, _, _ -> canRead.value },
                changed = { error("unexpected write") },
                deleted = { _, _ -> error("unexpected delete") },
                unauthorized = { error("unexpected expiry") },
            )
        val rows =
            listOf(
                DirectorySession(
                    profileSessionKey("alpha", "normal"),
                    setOf(profileSessionKey("alpha", "normal")),
                    "普通对话",
                    0L,
                    false,
                    deletionLineage = setOf(profileSessionKey("alpha", "normal"), profileSessionKey("alpha", "normal_seg")),
                    source = "cli",
                ),
                DirectorySession(
                    profileSessionKey("alpha", "pinned"),
                    setOf(profileSessionKey("alpha", "pinned")),
                    "置顶对话",
                    0L,
                    false,
                    pinned = true,
                    source = "cli",
                ),
                DirectorySession(
                    profileSessionKey("alpha", "broken"),
                    setOf(profileSessionKey("alpha", "broken")),
                    "失败对话",
                    0L,
                    false,
                    source = "cli",
                ),
            )
        ui.setContent {
            HermesTheme(darkTheme = false) {
                SessionBatchScreen(access, directory = rows, onClose = {})
            }
        }
        reveal("全选")
        ui.onNodeWithText("全选").performScrollTo().performClick()
        ui.onNodeWithText("更多").performClick()
        ui.onNodeWithText("核对要删除的对话").performScrollTo().performClick()
        ui.waitUntil(5_000L) {
            runCatching { ui.onNodeWithText("确认永久删除（1 条）").assertIsEnabled() }.isSuccess
        }

        reveal("置顶保护已开启")
        ui.onNodeWithText("将删除 1 个对话，共 2 条记录（含主会话）", substring = true).assertIsDisplayed()
        reveal("已保留 1 条置顶对话")
        ui.onNodeWithText("已保留 1 条置顶对话").performScrollTo().assertIsDisplayed()
        reveal("1 项核对未完成")
        ui.onNodeWithText("1 项核对未完成").performScrollTo().assertIsDisplayed()
        reveal("删除范围：共 2 条记录（含主会话）")
        ui.onNodeWithText("删除范围：共 2 条记录（含主会话）").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("删除范围：共 1 条记录（含主会话）").assertDoesNotExist()
        ui.onNodeWithText("确认永久删除（1 条）").assertIsEnabled()

        reveal("改为包含置顶")
        ui.onNodeWithText("改为包含置顶").performScrollTo().performClick()
        ui.waitUntil(5_000L) {
            runCatching { ui.onNodeWithText("确认永久删除（2 条）").assertIsEnabled() }.isSuccess
        }
        reveal("包含置顶对话")
        ui.onNodeWithText("将删除 2 个对话，共 3 条记录（含主会话）", substring = true).assertIsDisplayed()
        ui.onNodeWithText("已保留 1 条置顶对话").assertDoesNotExist()
        reveal("1 项核对未完成")
        ui.onNodeWithText("1 项核对未完成").performScrollTo().assertIsDisplayed()
        reveal("删除范围：共 2 条记录（含主会话）")
        ui.onNodeWithText("删除范围：共 2 条记录（含主会话）").performScrollTo().assertIsDisplayed()
        reveal("删除范围：共 1 条记录（含主会话）")
        ui.onNodeWithText("删除范围：共 1 条记录（含主会话）").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("确认永久删除（2 条）").assertIsEnabled()

        reveal("普通对话")
        ui
            .onAllNodesWithText("核对完整对象")
            .onFirst()
            .performScrollTo()
            .performClick()
        ui.onNodeWithText("完整对话编号").assertIsDisplayed()
        ui.onNodeWithText("normal_seg", substring = true).assertIsDisplayed()

        ui.runOnIdle { canRead.value = false }
        ui.onNodeWithText("完整对话编号").assertDoesNotExist()
        ui.onNodeWithText("normal_seg", substring = true).assertDoesNotExist()
        ui.onNodeWithText("普通对话").assertDoesNotExist()
        ui.onNodeWithText("对话编号 normal").assertDoesNotExist()
        ui.onAllNodesWithText("对话已不可访问").onFirst().assertIsDisplayed()

        ui.runOnIdle { canRead.value = true }
        ui.onNodeWithText("完整对话编号").assertDoesNotExist()
        assertEquals(true, paths.all { it.startsWith("GET ") })
    }
}
