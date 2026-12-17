package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AboutHermesTest {
    @Test
    fun publicVersionKeepsTheBuildNumberWithoutAnEngineeringLabel() {
        val release = ClientBuild("1.0.4", 42L, false)
        assertEquals("1.0.4（42）", release.displayVersion)
        assertTrue(release.diagnostics("14", false, null).contains("正式构建"))
    }

    @Test
    fun numberedPreviewIsNotReportedAsAStableBuild() {
        assertTrue(ClientBuild("1.0.4-preview.2", 34L, false).version.contains("预览"))
    }

    private val build = ClientBuild("1.2.3", 55L, true)
    private val secret = "secret-EXAMPLE"

    @Test
    fun diagnosticSummaryUsesOnlyLocalBuildAndKnownStates() {
        val server =
            SettingsServerEntry(
                originKey = "https://$secret.example",
                name = secret,
                address = secret,
                health =
                    ServerHealthSnapshot(
                        "https://$secret.example",
                        ServerHealthState.GATEWAY_STOPPED,
                        version = secret,
                        checkedAt = 1_800_000_000_000,
                    ),
                accountLabel = "id=$secret",
                accountSubLabel = "user@$secret.example",
                authProviders = listOf(DashboardAuthProviderOption(secret, secret, true)),
                lastProvider = secret,
                discoveryError = "Bearer $secret",
                isCurrent = true,
                signedIn = true,
            )
        val text = build.diagnostics("14.0", true, server)
        assertTrue(text.contains("1.2.3") && text.contains("55") && text.contains("Debug"))
        assertTrue(text.contains("Android 14\n"))
        assertTrue(text.contains("服务已停止"))
        assertTrue(text.contains("检测时间"))
        assertTrue(text.contains("登录方式获取失败"))
        assertFalse(text.contains(secret))
        assertEquals(build.diagnostics("14", true, null), build.diagnostics("14", true, server.copy(isCurrent = false)))
        val local = build.diagnostics("14", false, null)
        assertEquals(local, build.diagnostics("14", false, server))
        assertTrue(local.contains("未登录"))
        assertFalse(local.contains("服务已停止"))
    }

    @Test
    fun sideBySidePreviewNeverReportsItselfAsASignedRelease() {
        val preview = ClientBuild("1.0.4-preview", 27, false)
        assertEquals("1.0.4-preview（27） · 预览", preview.version)
        val summary = preview.diagnostics("14", false, null)
        assertTrue(summary.contains(preview.version))
        assertFalse(summary.contains("正式构建"))
        assertEquals("1.0.0（23） · 正式构建", ClientBuild("1.0.0", 23, false).version)
        assertEquals("1.0.0（23） · Debug", ClientBuild("1.0.0", 23, true).version)
    }
}
