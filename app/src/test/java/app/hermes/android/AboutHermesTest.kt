package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AboutHermesTest {
    private val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)

    @Test
    fun publicVersionKeepsTheBuildNumberWithoutAnEngineeringLabel() {
        val release = ClientBuild("1.0.4", 42L, false)
        assertEquals("1.0.4（42）", release.displayVersion)
        assertTrue(release.diagnostics(zhRes, "14", false, null).contains("正式构建"))
    }

    @Test
    fun numberedPreviewIsNotReportedAsAStableBuild() {
        assertTrue(ClientBuild("1.0.4-preview.2", 34L, false).version.contains("预览"))
    }

    @Test
    fun remoteRecheckOnlyExplainsKnownNetworkRestrictions() {
        val lan = NetworkEnvironment(kind = RouteKind.WIFI, internet = false, validated = false)
        assertNull(remoteDiagnosticHint(lan))
        assertNull(remoteDiagnosticHint(NetworkEnvironment()))
        assertNull(remoteDiagnosticHint(NetworkEnvironment(RouteKind.NONE), "https://127.0.0.1:4199/"))
        assertNull(remoteDiagnosticHint(lan.copy(blocked = true), "https://[::1]:4199/"))
        assertTrue(remoteDiagnosticHint(NetworkEnvironment(RouteKind.NONE), "https://192.168.1.2/") != null)
        assertNull(remoteDiagnosticHint(lan.copy(kind = RouteKind.VPN, captive = true)))
        assertEquals("系统已限制应用联网。解除限制后再检查。", remoteDiagnosticHint(lan.copy(blocked = true)))
        assertEquals("手机未连接网络。连接服务器所在的网络后再检查。", remoteDiagnosticHint(NetworkEnvironment(kind = RouteKind.NONE)))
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
        val text = build.diagnostics(zhRes, "14.0", true, server)
        assertTrue(text.contains("1.2.3") && text.contains("55") && text.contains("Debug"))
        assertTrue(text.contains("Android 14\n"))
        assertTrue(text.contains("服务已停止"))
        assertTrue(text.contains("检测时间"))
        assertTrue(text.contains("登录方式获取失败"))
        assertFalse(text.contains(secret))
        assertEquals(build.diagnostics(zhRes, "14", true, null), build.diagnostics(zhRes, "14", true, server.copy(isCurrent = false)))
        val local = build.diagnostics(zhRes, "14", false, null)
        assertEquals(local, build.diagnostics(zhRes, "14", false, server))
        assertTrue(local.contains("未登录"))
        assertFalse(local.contains("服务已停止"))
    }

    private val current = SettingsServerEntry("https://example.invalid/", secret, secret, isCurrent = true, signedIn = true)

    @Test
    fun discoveryAndLocalStatusDistinguishUnknownPendingAbsentAndNotApplicable() {
        fun summary(server: SettingsServerEntry) = build.diagnostics(zhRes, "14", true, server)
        assertTrue(summary(current).endsWith("登录方式未检测"))
        assertTrue(summary(current.copy(discoveryPending = true)).endsWith("正在获取登录方式"))
        assertTrue(summary(current.copy(loginCheck = ServerCheck(checking = true))).endsWith("正在获取登录方式"))
        assertTrue(summary(current.copy(discoveryChecked = true)).endsWith("未发现手机登录方式"))
        val providers = current.copy(authProviders = listOf(DashboardAuthProviderOption(secret, secret, true)))
        assertTrue(summary(providers).endsWith("已获取登录方式"))
        assertFalse(summary(providers).contains(secret))
        val local = summary(providers.copy(isLocal = true, health = ServerHealthSnapshot(current.originKey, ServerHealthState.HEALTHY)))
        assertTrue(local.contains("运行中"))
        assertTrue(local.contains("本机运行无需服务器登录。"))
        assertFalse(local.contains("登录方式"))
        assertFalse(local.contains("站点检测"))
    }

    @Test
    fun refreshSeparatesPriorObservationFromCurrentFailureAndIndependentCooldowns() {
        val cached =
            current.copy(
                health = ServerHealthSnapshot(current.originKey, ServerHealthState.DEGRADED, secret, checkedAt = 1_800_000_000_000L),
                authProviders = listOf(DashboardAuthProviderOption(secret, secret, false)),
            )
        val pending =
            build.diagnostics(
                zhRes,
                "14",
                true,
                cached.copy(healthCheck = ServerCheck(checking = true), discoveryPending = true),
                now = 1000L,
            )
        assertTrue(pending.contains("上次站点检测　服务受限"))
        assertTrue(pending.contains("正在检查连接"))
        assertTrue(pending.contains("上次已获取登录方式"))
        assertTrue(pending.contains("正在获取登录方式"))
        val failed =
            cached.copy(
                healthCheck = ServerCheck(issue = ServiceIssue.RATE_LIMITED, retryAtMs = 3_501L),
                discoveryError = "Bearer $secret",
                loginCheck = ServerCheck(issue = ServiceIssue.PERMISSION, retryAtMs = 61_000L),
            )
        val text = build.diagnostics(zhRes, "14", true, failed, now = 1_000L)
        assertTrue(text.contains("上次站点检测　服务受限"))
        assertTrue(text.contains("检测时间"))
        assertTrue(text.contains("本次检查　" + connectionProblem(zhRes, ServiceIssue.RATE_LIMITED)))
        assertTrue(text.contains("连接检查　3 秒后重试"))
        assertTrue(text.contains("登录方式获取失败　" + connectionProblem(zhRes, ServiceIssue.PERMISSION)))
        assertTrue(text.contains("登录方式　1 分钟后重试"))
        assertFalse(text.contains(secret))
        val elapsed = build.diagnostics(zhRes, "14", true, failed, now = 61_000L)
        assertFalse(elapsed.contains("秒后重试"))
        assertFalse(elapsed.contains("分钟后重试"))
        assertFalse(build.diagnostics(zhRes, "14", true, failed.copy(isCurrent = false)).contains("服务受限"))
        val mismatched = failed.copy(health = ServerHealthSnapshot("other", ServerHealthState.HEALTHY))
        assertFalse(build.diagnostics(zhRes, "14", true, mismatched).contains("在线正常"))
    }

    @Test
    fun sideBySidePreviewNeverReportsItselfAsASignedRelease() {
        val preview = ClientBuild("1.0.4-preview", 27, false)
        assertEquals("1.0.4-preview（27） · 预览", preview.version)
        val summary = preview.diagnostics(zhRes, "14", false, null)
        assertTrue(summary.contains(preview.version))
        assertFalse(summary.contains("正式构建"))
        assertEquals("1.0.0（23） · 正式构建", ClientBuild("1.0.0", 23, false).version)
        assertEquals("1.0.0（23） · Debug", ClientBuild("1.0.0", 23, true).version)
    }

    @Test
    fun offlineLinkNoticeIsSharedAndCopyLabelsAreDistinctPerDestination() {
        assertTrue(shouldShareOfflineLinkNotice(ServiceIssue.OFFLINE))
        for (nonOffline in listOf(null, ServiceIssue.APP_RESTRICTED, ServiceIssue.DNS, ServiceIssue.TIMEOUT, ServiceIssue.CAPTIVE_PORTAL)) {
            assertFalse(shouldShareOfflineLinkNotice(nonOffline))
        }
        val repo = "https://github.com/505406227/hermes-android"
        val all = aboutExternalLinks(repo, includeLatestRelease = true)
        assertEquals(7, all.size)
        assertEquals(all.size, all.map { it.copyLabel }.distinct().size)
        assertEquals(all.size, all.map { it.url }.distinct().size)
        for (entry in all) {
            assertTrue(entry.copyLabel, entry.copyLabel.startsWith("复制") && entry.copyLabel.endsWith("链接"))
            assertFalse(entry.copyLabel, entry.copyLabel == "复制链接" || entry.copyLabel.contains("离线"))
        }
        val withUpdater = aboutExternalLinks(repo, includeLatestRelease = false)
        assertEquals(6, withUpdater.size)
        assertTrue(withUpdater.none { it.url.endsWith("/releases/latest") })
    }
}
