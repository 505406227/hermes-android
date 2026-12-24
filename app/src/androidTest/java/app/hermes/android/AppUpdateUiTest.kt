package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppUpdateUiTest {
    @get:Rule val ui = createComposeRule()
    private val app: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(app.cacheDir, "check-update-" + UUID.randomUUID())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val data = "only test content".encodeToByteArray()

    // Synthetic feed, APK, and routes share a single fixture. Never depend on the AVD's previous radio state.
    private val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false)
    private val mobile = NetworkEnvironment(RouteKind.MOBILE, internet = true, validated = true, metered = true)
    private val routes = MutableStateFlow(wifi)
    private val services = ServiceAvailability(routes = routes)

    private fun unmetered() = routes.value.mayHaveInternet && routes.value.metered == false

    private val offered =
        ClientRelease(
            requireNotNull(StableBuild.from("v1.0.4-36")),
            data.size.toLong(),
            data.toByteString().sha256().hex(),
            "更新可在后台准备。\n支持断点续传。",
        )

    @After fun close() {
        scope.cancel()
        services.retire()
        root.deleteRecursively()
    }

    @Test fun onlyAnAvailableReleaseAddsAQuietShortcutAndItOpensOnDemand() {
        var latest: ClientRelease? = null
        val store =
            AppUpdateStore(root, { target, _, _ ->
                Response
                    .Builder()
                    .request(Request.Builder().url(target.apkUrl).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(data.toResponseBody())
                    .build()
            }) { _, _ -> true }
        routes.value = mobile
        val updates =
            AppUpdates(
                scope,
                35,
                ReleaseLookup {
                    _,
                    _,
                    _,
                    ->
                    latest
                },
                store,
                ::unmetered,
                {},
                initialAutomatic = true,
                services = services,
            )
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
        ui.onNodeWithText("用流量下载", substring = true).assertIsDisplayed()
        assertFalse(runBlocking { updates.backgroundDownload() })
        assertTrue(runBlocking { updates.request(offered, true).await() })
        ui.onNodeWithText("立即安装").assertIsDisplayed()
        latest = null
        assertTrue(runBlocking { updates.check().await() })
        ui.onNodeWithTag("update-dot").assertDoesNotExist()
        ui.onNodeWithTag("update-sheet").assertIsDisplayed()
        ui.onNodeWithText("立即安装").assertDoesNotExist()
    }

    @Test fun invalidPackageHasOneClearRecoveryActionAndAnExportShortcut() {
        val store =
            AppUpdateStore(root, { target, _, _ ->
                Response
                    .Builder()
                    .request(Request.Builder().url(target.apkUrl).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(ByteArray(data.size).toResponseBody())
                    .build()
            }) { _, _ -> error("corrupt package") }
        val updates = AppUpdates(scope, 35, ReleaseLookup { _, _, _ -> offered }, store, ::unmetered, {}, services = services)
        ui.setContent { HermesTheme { AppUpdateEntry(updates, home = false) } }
        ui.onNodeWithText("应用更新").performClick()
        ui.onNodeWithText("检查更新").performClick()
        ui.waitUntil(5000) { updates.state.value.release == offered }
        ui.onNodeWithTag("update-install").performScrollTo().performClick()
        ui.waitUntil(5000) { updates.state.value.stage == UpdateStage.Retry }
        ui.onNodeWithText("安装包校验未通过，请重新下载").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("导出诊断日志").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("立即安装").assertDoesNotExist()
        ui.onNodeWithText("SHA", substring = true).assertDoesNotExist()
    }

    @Test fun aDifferentSignerOffersNeitherInstallNorAPointlessLocalRecheck() {
        val store =
            AppUpdateStore(root, { target, _, _ ->
                Response
                    .Builder()
                    .request(Request.Builder().url(target.apkUrl).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(data.toResponseBody())
                    .build()
            }) { _, _ -> false }
        val updates = AppUpdates(scope, 35, ReleaseLookup { _, _, _ -> offered }, store, ::unmetered, {}, services = services)
        ui.setContent { HermesTheme { AppUpdateEntry(updates, home = false) } }
        ui.onNodeWithText("应用更新").performClick()
        ui.onNodeWithText("检查更新").performClick()
        ui.waitUntil(5000) { updates.state.value.release == offered }
        ui.onNodeWithTag("update-install").performScrollTo().performClick()
        ui.waitUntil(5000) { updates.state.value.stage == UpdateStage.Blocked }
        ui.onNodeWithText("签名不匹配，无法安装").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("检查更新").assertExists()
        ui.onNodeWithTag("update-install").assertDoesNotExist()
        ui.onNodeWithText("导出诊断日志").performScrollTo().assertIsDisplayed()
    }

    @Test fun manualCheckReportsCurrentOnlyAfterARealCheck() {
        val store = AppUpdateStore(root, { _, _, _ -> error("no download") }) { _, _ -> false }
        routes.value = mobile
        val updates = AppUpdates(scope, 36, ReleaseLookup { _, _, _ -> null }, store, ::unmetered, {}, services = services)
        ui.setContent { HermesTheme { AppUpdateEntry(updates, home = false) } }
        ui.onNodeWithText("已是最新版本").assertDoesNotExist()
        ui.onNodeWithText("应用更新").performClick()
        ui.onNode(isToggleable() and hasText("自动下载更新")).assertIsOff()
        ui.onNodeWithText("检查更新").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("已是最新版本").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("已是最新版本").assertIsDisplayed()
        ui.onNodeWithTag("update-sheet").assertIsDisplayed()
    }

    @Test fun openingAboutDoesNotPollAndTheSwitchNeverHidesTheOffer() {
        routes.value = mobile
        val lookups = AtomicInteger()
        val store = AppUpdateStore(root, { _, _, _ -> error("Unexpected download") }) { _, _ -> false }
        val updates =
            AppUpdates(
                scope,
                35,
                ReleaseLookup { _, _, _ ->
                    lookups.incrementAndGet()
                    offered
                },
                store,
                ::unmetered,
                {},
                services = services,
            )
        ui.setContent {
            HermesTheme {
                Column {
                    UpdateDot(updates = updates)
                    AppUpdateEntry(updates, home = true)
                    AppUpdateEntry(updates, home = false)
                }
            }
        }
        ui.onNodeWithTag("update-dot").assertDoesNotExist()
        ui.onNodeWithText("应用更新").performClick()
        val toggle = ui.onNode(isToggleable() and hasText("自动下载更新"))
        toggle.assertIsOff()
        ui.onNodeWithText("开启后每小时", substring = true).assertDoesNotExist()
        ui
            .onNodeWithText("仅在非计费网络自动下载，安装前由你确认。关闭「自动下载更新」后仍会向 GitHub 检查新版本。")
            .assertDoesNotExist()
        ui.runOnIdle { check(lookups.get() == 0) }
        ui.onNodeWithText("检查更新").performClick()
        ui.waitUntil(5000) { updates.state.value.release == offered }
        ui.onNodeWithTag("update-dot").assertIsDisplayed()
        ui.onNodeWithTag("update-install").performScrollTo().assertIsDisplayed()
        toggle.performScrollTo().performClick()
        toggle.assertIsOn()
        ui.onNodeWithTag("update-dot").assertIsDisplayed()
        toggle.performClick()
        toggle.assertIsOff()
        ui.onNodeWithTag("update-dot").assertIsDisplayed()
        ui.onNodeWithTag("update-sheet").assertIsDisplayed()
    }

    @Test fun aForegroundCheckShowsTheShortcutWithDownloadsOffAndWaitsForATap() {
        val downloads = AtomicInteger()
        val store =
            AppUpdateStore(root, { target, _, _ ->
                downloads.incrementAndGet()
                Response
                    .Builder()
                    .request(Request.Builder().url(target.apkUrl).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(data.toResponseBody())
                    .build()
            }) { _, _ -> true }
        val updates = AppUpdates(scope, 35, ReleaseLookup { _, _, _ -> offered }, store, ::unmetered, {}, services = services)
        ui.setContent {
            HermesTheme {
                Column {
                    UpdateDot(updates = updates)
                    AppUpdateEntry(updates, home = true)
                }
            }
        }
        updates.foreground()
        ui.waitUntil(5000) { updates.state.value.release == offered }
        repeat(3) { updates.foreground() }
        assertTrue(runBlocking { updates.check(automatic = true).await() })
        ui.onNodeWithTag("update-dot").assertIsDisplayed()
        ui.onNodeWithTag("update-sheet").assertDoesNotExist()
        ui.onNodeWithText("有新版本").performClick()
        ui.onNode(isToggleable() and hasText("自动下载更新")).assertIsOff()
        ui.runOnIdle { check(downloads.get() == 0) }
        ui.onNodeWithTag("update-install").performScrollTo().performClick()
        ui.waitUntil(5000) { updates.state.value.stage == UpdateStage.Ready }
        ui.onNodeWithText("立即安装").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { check(downloads.get() == 1) }
    }

    @Test fun cachedOfferWaitsForAnExplicitDownloadAfterOfflineAndRestrictedRoutes() {
        val downloads = AtomicInteger()
        val store =
            AppUpdateStore(root, { target, _, _ ->
                downloads.incrementAndGet()
                Response
                    .Builder()
                    .request(Request.Builder().url(target.apkUrl).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(data.toResponseBody())
                    .build()
            }) { _, _ -> true }
        val updates = AppUpdates(scope, 35, ReleaseLookup { _, _, _ -> offered }, store, ::unmetered, {}, services = services)
        assertTrue(runBlocking { updates.check().await() })
        val offline = NetworkEnvironment(RouteKind.NONE)
        routes.value = wifi.transition(offline, changedRoute = true)
        ui.setContent { HermesTheme { AppUpdateEntry(updates, home = false) } }
        ui.onNodeWithText("应用更新").performClick()
        val install = ui.onNodeWithTag("update-install")
        ui.onNodeWithText("手机离线。联网后重试。").performScrollTo().assertIsDisplayed()
        install.performScrollTo().assertIsNotEnabled()
        ui.runOnIdle { check(downloads.get() == 0) }

        routes.value = routes.value.transition(mobile.copy(blocked = true), changedRoute = true)
        ui.onNodeWithText("此应用联网受限。请检查系统联网设置。").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("手机离线。联网后重试。").assertDoesNotExist()
        install.performScrollTo().assertIsNotEnabled()
        ui.runOnIdle { check(downloads.get() == 0) }

        routes.value = routes.value.transition(mobile, changedRoute = false)
        ui.onNodeWithText("用流量下载", substring = true).performScrollTo().assertIsDisplayed()
        install.assertIsEnabled()
        ui.runOnIdle { check(downloads.get() == 0) }
        install.performClick()
        ui.waitUntil(5000) { updates.state.value.stage == UpdateStage.Ready }
        routes.value = routes.value.transition(offline, changedRoute = true)
        ui.onNodeWithText("立即安装").performScrollTo().assertIsDisplayed()
        install.assertIsEnabled()
        ui.runOnIdle { check(downloads.get() == 1) }
    }

    @Test fun aSlowWakeDoesNotDisableLocalInstallationOrCreateASecondLookup() {
        val calls = AtomicInteger()
        val finish = CountDownLatch(1)
        val store =
            AppUpdateStore(root, { target, _, _ ->
                Response
                    .Builder()
                    .request(Request.Builder().url(target.apkUrl).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(data.toResponseBody())
                    .build()
            }) { _, _ -> true }
        val updates =
            AppUpdates(
                scope,
                35,
                ReleaseLookup { _, _, _ ->
                    if (calls.incrementAndGet() > 1) check(finish.await(30, TimeUnit.SECONDS))
                    offered
                },
                store,
                ::unmetered,
                {},
                services = services,
            )
        assertTrue(runBlocking { updates.check().await() && updates.request(offered, false).await() })
        ui.setContent { HermesTheme { AppUpdateEntry(updates, home = true) } }
        try {
            updates.foreground()
            ui.waitUntil(5000) { updates.state.value.checking }
            ui.onNodeWithText("更新已就绪").performClick()
            ui.onNodeWithTag("update-install").performScrollTo().assertIsEnabled()
            ui.onNodeWithText("检查更新").performScrollTo().performClick()
            ui.onNodeWithText("检查中").assertIsDisplayed()
            ui.onNodeWithTag("update-install").assertIsEnabled()
        } finally {
            finish.countDown()
        }
        ui.waitUntil(5000) { !updates.state.value.checking }
        ui.runOnIdle { check(calls.get() == 2) }
    }
}
