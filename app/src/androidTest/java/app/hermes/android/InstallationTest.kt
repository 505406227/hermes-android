package app.hermes.android

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstallationTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun aboutLinksOpenOnlyTheSelectedPublicDestination() {
        val opened = mutableListOf<String>()
        val targets = mutableListOf<String?>()
        val services = ServiceAvailability(routes = MutableStateFlow(NetworkEnvironment()))
        val links =
            ProjectLinks(services, ProjectLinkHandlers(playStore = true, browsers = listOf("test.browser"))) { intent ->
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertTrue(intent.extras == null)
                opened += requireNotNull(intent.dataString)
                targets += intent.`package`
            }
        ui.setContent {
            HermesTheme { AboutHermes(onBack = {}, signedIn = false, links = links) }
        }
        val repository = "https://github.com/505406227/hermes-android"
        ui.runOnIdle { assertTrue(opened.isEmpty()) }
        for (label in listOf(
            "查看 Hermes Agent 源码",
            "Nous Research 官网",
            "在 Google Play 查看官方应用",
            "Hermes Android 仓库",
            "查看 Hermes Android 最新版本",
            "反馈问题",
        )) {
            ui.onNodeWithText(label).performScrollTo().performClick()
        }
        ui.onNodeWithText("诊断信息").performScrollTo().performClick()
        ui.onNodeWithText("反馈问题").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(
                listOf(
                    "https://github.com/NousResearch/hermes-agent",
                    "https://nousresearch.com/",
                    "https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile",
                    repository,
                    "$repository/releases/latest",
                    "$repository/issues",
                    "$repository/issues",
                ),
                opened,
            )
            assertEquals(
                listOf(
                    "test.browser",
                    "test.browser",
                    "com.android.vending",
                    "test.browser",
                    "test.browser",
                    "test.browser",
                    "test.browser",
                ),
                targets,
            )
            assertEquals(ServiceStatus.UNKNOWN, services.state(OfficialHermesPlay.target).status)
        }
        services.retire()
    }

    @Test
    fun localBuildKeepsItsOwnLauncherAndFileProvider() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.packageManager
        val id = context.packageName
        assertEquals("app.hermes.android.debug", id)
        assertEquals(ComponentName(context, MainActivity::class.java), manager.getLaunchIntentForPackage(id)?.component)
        val launcher =
            android.content
                .Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                .setPackage(id)
        assertEquals(1, manager.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0)).size)
        val service =
            manager.getServiceInfo(
                ComponentName(context, app.hermes.android.gateway.GatewayService::class.java),
                PackageManager.ComponentInfoFlags.of(0),
            )
        assertFalse(service.exported)
        assertEquals(id, service.packageName)
        assertEquals(context.applicationInfo.uid, service.applicationInfo.uid)
        assertTrue(context.assets.open("runtime.tgz").use { it.read() == 0x1f })
        assertTrue(context.assets.open("omni.ja").use { it.read() >= 0 })
        val provider = requireNotNull(manager.resolveContentProvider("$id.composer", PackageManager.ComponentInfoFlags.of(0)))
        assertEquals(id, provider.packageName)
        assertFalse(provider.exported)
        assertEquals("https://github.com/505406227/hermes-android", context.getString(R.string.client_repository))
    }
}
