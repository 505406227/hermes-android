package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ProviderQuotaTest {
    private val now = Instant.parse("2026-06-02T12:00:00Z").toEpochMilli()

    private fun time(delta: Long) = Instant.ofEpochMilli(now + delta).toString()

    private fun windows(
        label: String = "每周",
        percent: Int = 25,
        scope: String = "account",
    ) = JSONArray()
        .put(
            JSONObject()
                .put(
                    "label",
                    label,
                ).put("used_percent", percent)
                .put("scope", scope)
                .put("resets_at", time(120_000)),
        )

    private fun row(usage: JSONObject) =
        JSONObject()
            .put("slug", "sample")
            .put("name", "服务商")
            .put("authenticated", true)
            .put("models", JSONArray().put("demo"))
            .put("usage", usage)

    private fun pool(
        id: String,
        state: String,
    ) = JSONObject()
        .put("id", id)
        .put("label", "sensitive")
        .put("windows", windows("模型窗口", 80, "model"))
        .put("state", state)

    @Test fun pooledUsageIsPerAccountWithoutIdentifiersOrArtificialAggregate() {
        val usage =
            JSONObject()
                .put("windows", windows("错误汇总"))
                .put("on_demand", true)
                .put(
                    "accounts",
                    JSONArray()
                        .put(pool("secret-id-1", "ready"))
                        .put(pool("secret-id-2", "limited"))
                        .put(pool("secret-id-3", "unknown"))
                        .put(pool("secret-id-4", "unavailable")),
                )
        val quota = row(usage).providerQuota(now)!!
        assertFalse(quota.onDemand)
        val lines = quota.describe(now).joinToString(" ")
        assertTrue(lines.contains("账号 1"))
        assertTrue(lines.contains("仅该模型 · 模型窗口 · 剩余 20%"))
        assertTrue(lines.contains("账号 2 · 已受限"))
        assertTrue(lines.contains("账号 3 · 暂无有效读数"))
        assertTrue(lines.contains("账号 4 · 账号不可用"))
        assertFalse(lines.contains("错误汇总"))
        assertFalse(lines.contains("sensitive") || lines.contains("secret-id"))
        assertFalse(quota.toString().contains("secret-id"))
        assertFalse(quota.describe(now + 120_000).joinToString().contains("%"))
    }

    @Test fun expiredWindowsAndLastKnownReadingsDisappearWithoutAnotherCatalogRead() {
        val previous =
            JSONObject()
                .put("windows", windows())
                .put("as_of", time(-20_000))
                .put(
                    "reason",
                    "throttled",
                ).put("expires_at", time(30_000))
                .put("retry_at", time(10_000))
        val quota = row(JSONObject().put("last_known", previous)).providerQuota(now)!!
        val lines = quota.describe(now).joinToString()
        assertTrue(lines.contains("读取受限") && lines.contains("上次读数") && lines.contains("剩余 75%"))
        assertEquals(now + 10_000, quota.nextUpdate(now))
        assertEquals(now + 30_000, quota.nextUpdate(now + 10_000))
        assertFalse(quota.describe(now + 30_000).joinToString().contains("%"))
        val broken =
            row(
                JSONObject().put("last_known", previous.put("expires_at", "bad")),
            ).providerQuota(now)!!
        assertFalse(broken.describe(now).joinToString().contains("%"))
        val live =
            row(
                JSONObject().put(
                    "windows",
                    windows().apply {
                        getJSONObject(0).remove("resets_at")
                    },
                ),
            ).providerQuota(now)!!
        assertFalse(live.describe(now + QUOTA_MAX_AGE_MS).joinToString().contains("%"))
    }

    @Test fun onDemandReadsOnlyADeclaredConfiguredProviderAndKeepsItsCatalogUnchanged() {
        val provider = row(JSONObject().put("on_demand", true).put("windows", windows()))
        val response =
            JSONObject()
                .put(
                    "profile",
                    "alpha",
                ).put("providers", JSONArray().put(provider))
        val catalog = projectDesensitizedModelCatalog(response, "alpha")
        val summary = catalog.providers.single().quota!!
        assertTrue(summary.onDemand)
        assertTrue(summary.windows.isEmpty())
        assertTrue(response.pickerQuotas("beta", setOf("sample")).isEmpty())
        assertTrue(response.pickerQuotas("alpha", setOf("unrelated")).isEmpty())
        val detail = response.pickerQuotas("alpha", setOf("sample")).getValue("sample")
        assertEquals(25.0, detail.windows.single().used, 0.0)
        assertEquals(listOf("demo"), catalog.providers.single().models)
        assertTrue(summary.windows.isEmpty())
        assertNull(provider.put("authenticated", false).providerQuota())
        assertNull(provider.put("authenticated", true).put("is_user_defined", true).providerQuota())
    }

    @Test fun usageFlagCannotRefreshOrAlterASessionAndLegacyServersStayOnTheOrdinaryRoute() {
        val profile = NativeWorkspaceAccess.Profile("alpha")
        val usage = JSONObject().put("picker_usage", true)
        assertTrue(profile.allows("model.options", usage))
        assertFalse(chatCallAllowed(NativeChatContract.SessionAuthority, "model.options", usage))
        assertFalse(profile.allows("model.options", JSONObject().put("picker_usage", "true")))
        assertFalse(profile.allows("model.options", usage.put("refresh", true)))
        assertTrue(profile.allows("model.options", JSONObject().put("include_unconfigured", false)))
        assertFalse(HermesFeatures.parse("1.0.0").providerUsage)
        assertTrue(HermesFeatures.parse("1.0.4").providerUsage)
    }
}
