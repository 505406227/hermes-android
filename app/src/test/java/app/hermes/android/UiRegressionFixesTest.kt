package app.hermes.android

import android.content.pm.PackageInstaller
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRegressionFixesTest {
    @Test
    fun installSessionErrorMessageCoversEveryPackageInstallerOutcome() {
        assertNull(AndroidUpdates.installSessionErrorMessage(PackageInstaller.STATUS_SUCCESS))
        assertEquals("已取消安装", AndroidUpdates.installSessionErrorMessage(PackageInstaller.STATUS_FAILURE_ABORTED))
        assertTrue(AndroidUpdates.installSessionErrorMessage(PackageInstaller.STATUS_FAILURE_STORAGE)!!.contains("空间不足"))
        assertTrue(AndroidUpdates.installSessionErrorMessage(PackageInstaller.STATUS_FAILURE_CONFLICT)!!.contains("签名"))
        assertTrue(AndroidUpdates.installSessionErrorMessage(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE)!!.contains("不兼容"))
        assertTrue(AndroidUpdates.installSessionErrorMessage(PackageInstaller.STATUS_FAILURE_INVALID)!!.contains("解析"))
        assertTrue(AndroidUpdates.installSessionErrorMessage(PackageInstaller.STATUS_FAILURE_BLOCKED)!!.contains("阻止"))
        assertEquals("安装未完成：boom", AndroidUpdates.installSessionErrorMessage(PackageInstaller.STATUS_FAILURE, "boom"))
    }

    @Test
    fun transferByteAndSpeedFormattersStayReadable() {
        assertEquals("275.1 MB", AndroidUpdates.formatTransferBytes(275_056_516L))
        assertEquals("512 KB", AndroidUpdates.formatTransferBytes(512_000L))
        assertEquals("12 B", AndroidUpdates.formatTransferBytes(12L))
        assertEquals("", AndroidUpdates.formatTransferSpeed(0L))
        assertEquals("12.5 MB/s", AndroidUpdates.formatTransferSpeed(12_500_000L))
        assertEquals("640 KB/s", AndroidUpdates.formatTransferSpeed(640_000L))
    }

    @Test
    fun customAndSilentModelsDefaultToReasoningEnabledUnlessExplicitlyDisabled() {
        val raw =
            JSONObject()
                .put("provider", "custom")
                .put("model", "deepseek-v4.1-flash:1214")
                .put(
                    "providers",
                    JSONArray().put(
                        JSONObject()
                            .put("slug", "ollama-cloud")
                            .put("name", "Ollama Cloud")
                            .put("is_current", true)
                            .put("authenticated", true)
                            .put("aliases", JSONArray().put("ollama"))
                            .put(
                                "models",
                                JSONArray()
                                    .put("deepseek-v4.1-flash:1214")
                                    .put("non-reasoning-model"),
                            ).put(
                                "capabilities",
                                JSONObject()
                                    .put("non-reasoning-model", JSONObject().put("reasoning", false)),
                            ),
                    ),
                )
        val catalog = projectDesensitizedModelCatalog(raw)
        assertEquals("ollama-cloud", catalog.currentProvider)
        // Silent catalog entry defaults to allowed reasoning efforts (matching upstream Hermes v1.0.8 inventory.py:653).
        assertEquals(
            allowedReasoningEfforts.toList(),
            catalog.effortsFor("custom", "deepseek-v4.1-flash:1214", defaultWhenSilent = true),
        )
        assertEquals(
            allowedReasoningEfforts.toList(),
            catalog.effortsFor("ollama", "deepseek-v4.1-flash:1214", defaultWhenSilent = true),
        )
        // Unlisted custom model still offers reasoning when silent.
        assertEquals(
            allowedReasoningEfforts.toList(),
            catalog.effortsFor("custom", "unlisted-model", defaultWhenSilent = true),
        )
        // Explicitly disabled model remains unsupported.
        assertTrue(catalog.isReasoningExplicitlyDisabled("ollama-cloud", "non-reasoning-model"))
        assertTrue(catalog.effortsFor("custom", "non-reasoning-model", defaultWhenSilent = true).isEmpty())

        val paramState =
            SessionParameterState(
                visible = true,
                provider = "custom",
                model = "deepseek-v4.1-flash:1214",
                canSwitchModel = true,
                canSwitchReasoning = true,
            ).forCatalog(catalog).withRestrictions(null, null)
        assertTrue(paramState.canSwitchReasoning)
        assertNull(paramState.reasoningIssue)
        assertEquals(allowedReasoningEfforts.toList(), paramState.supportedReasoningEfforts)

        val disabledState =
            SessionParameterState(
                visible = true,
                provider = "custom",
                model = "non-reasoning-model",
                canSwitchModel = true,
                canSwitchReasoning = true,
            ).forCatalog(catalog).withRestrictions(null, null)
        assertFalse(disabledState.canSwitchReasoning)
        assertEquals(ControlIssue.Model, disabledState.reasoningIssue)
    }

    @Test
    fun statusBarMetricsDefaultOffAndApprovalBadgesDropRedundantNoise() {
        assertTrue(ChatStatusBarMetric.entries.none { it.defaultVisible })
        assertTrue(ChatStatusBarConfig().visibleItems().isEmpty())

        val noisyApproval =
            Part.Approval(
                requestId = "req-1",
                command = "rm -rf /tmp/test",
                description = "clean temp",
                choices = listOf("once", "session", "deny"),
                kind = "command",
                toolName = "terminal",
                access = "read",
                risk = "low",
            )
        assertTrue(formatApprovalSandboxBadges(noisyApproval).isEmpty())

        val riskyApproval =
            noisyApproval.copy(access = "read_write", risk = "high")
        val badges = formatApprovalSandboxBadges(riskyApproval)
        assertNotNull(badges.firstOrNull { it.first == "读写" && it.second == HermesBadgeTone.Warning })
        assertNotNull(badges.firstOrNull { it.first == "高风险" && it.second == HermesBadgeTone.Danger })
    }

    @Test
    fun updateRequestPauseByUserAndInstallDispatchRejectInvalidInputs() {
        val req = UpdateRequest(automatic = false)
        assertFalse(req.userPaused)
        assertFalse(req.stopped)
        req.pauseByUser()
        assertTrue(req.userPaused)
        assertTrue(req.stopped)

        var pendingCalls = 0
        var cancels = 0
        assertFalse(
            AndroidUpdates.dispatchInstallStatusValues(
                action = "wrong.action",
                sessionId = 1,
                fileId = "1-abc",
                status = PackageInstaller.STATUS_FAILURE_ABORTED,
                statusMessage = null,
                updates = null,
                onPendingUserAction = {
                    pendingCalls++
                    true
                },
                cancelInstallNotification = { cancels++ },
            ),
        )
        assertFalse(
            AndroidUpdates.dispatchInstallStatusValues(
                action = AndroidUpdates.ACTION_INSTALL_STATUS,
                sessionId = PackageInstaller.SessionInfo.INVALID_ID,
                fileId = "",
                status = PackageInstaller.STATUS_FAILURE_ABORTED,
                statusMessage = null,
                updates = null,
                onPendingUserAction = {
                    pendingCalls++
                    true
                },
                cancelInstallNotification = { cancels++ },
            ),
        )
        assertEquals(0, pendingCalls)
        assertEquals(0, cancels)
    }
}
