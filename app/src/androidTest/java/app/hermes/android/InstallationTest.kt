package app.hermes.android

import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
        val browser =
            object : UriHandler {
                override fun openUri(uri: String) {
                    opened += uri
                }
            }
        ui.setContent {
            CompositionLocalProvider(LocalUriHandler provides browser) {
                HermesTheme { AboutHermes(onBack = {}, signedIn = false) }
            }
        }
        val repository = "https://github.com/505406227/hermes-android"
        ui.runOnIdle { assertTrue(opened.isEmpty()) }
        for (label in listOf("项目主页", "Nous Research 官网", "查看更新")) {
            ui.onNodeWithText("$label ↗").performScrollTo().performClick()
        }
        ui.onNodeWithText("诊断与反馈").performScrollTo().performClick()
        ui.onNodeWithText("反馈问题 ↗").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(
                listOf(repository, "https://nousresearch.com/", "$repository/releases/latest", "$repository/issues"),
                opened,
            )
        }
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
