package app.hermes.android

import org.json.JSONObject
import java.text.DateFormat
import java.time.OffsetDateTime
import java.util.Date
import java.util.Locale

// Match the owner's maximum live snapshot age. Server reset/expiry times always win when earlier.
internal const val QUOTA_MAX_AGE_MS = 15 * 60_000L

internal data class QuotaWindow(
    val label: String,
    val used: Double,
    val reset: Long?,
    val modelOnly: Boolean,
)

internal data class QuotaAccount(
    val state: String,
    val reset: Long?,
    val windows: List<QuotaWindow>,
)

internal data class LastQuota(
    val at: Long,
    val expires: Long,
    val retry: Long?,
    val throttled: Boolean,
    val windows: List<QuotaWindow>,
)

internal data class ProviderQuota(
    val readAt: Long,
    val onDemand: Boolean,
    val unavailable: Boolean,
    val windows: List<QuotaWindow>,
    val accounts: List<QuotaAccount>,
    val last: LastQuota?,
) {
    // Never export account identifiers, labels, endpoints or raw model.options payloads.
    override fun toString() = "ProviderQuota(onDemand=$onDemand, accounts=${accounts.size})"

    fun nextUpdate(now: Long): Long? =
        buildList {
            add(readAt + QUOTA_MAX_AGE_MS)
            addAll(windows.mapNotNull { it.reset })
            for (account in accounts) {
                account.reset?.let(::add)
                addAll(account.windows.mapNotNull { it.reset })
            }
            last?.let { old ->
                add(old.expires)
                old.retry?.let(::add)
                addAll(old.windows.mapNotNull { it.reset })
            }
        }.filter { it > now }.minOrNull()

    fun describe(now: Long): List<String> =
        buildList {
            fun time(at: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(at))

            fun addWindows(rows: List<QuotaWindow>): Boolean {
                val visible = rows.filter { it.reset == null || it.reset > now }
                visible.forEach { row ->
                    val left = (100.0 - row.used).coerceIn(0.0, 100.0)
                    val amount =
                        if (left > 0 &&
                            left < 0.1
                        ) {
                            "<0.1"
                        } else {
                            String.format(Locale.ROOT, "%.1f", left).removeSuffix(".0")
                        }
                    val reset = row.reset?.let { " · ${time(it)} 重置" }.orEmpty()
                    val kind = if (row.modelOnly) "仅该模型 · " else ""
                    add("$kind${row.label} · 剩余 $amount%$reset")
                }
                return visible.isNotEmpty()
            }

            if (last != null) {
                val retry =
                    last.retry
                        ?.takeIf { it > now }
                        ?.let { " · ${time(it)} 后可重试" }
                        .orEmpty()
                add((if (last.throttled) "读取受限" else "更新失败") + retry)
                if (last.at <= now &&
                    now < last.expires &&
                    last.windows.any { it.reset == null || it.reset > now }
                ) {
                    add("上次读数 · ${time(last.at)}，仅供参考")
                    addWindows(last.windows)
                } else {
                    add("暂无有效读数")
                }
                return@buildList
            }
            if (now < readAt || now >= readAt + QUOTA_MAX_AGE_MS) {
                add("读数已过期，请重新打开模型列表")
                return@buildList
            }
            add("读取于 ${time(readAt)}")
            when {
                accounts.isNotEmpty() ->
                    accounts.forEachIndexed { i, account ->
                        val name = "账号 ${i + 1}"
                        val expired = account.reset?.let { it <= now } == true
                        when {
                            expired -> add("$name · 读数已过期")
                            account.state == "unavailable" -> add("$name · 账号不可用")
                            account.state == "unknown" -> add("$name · 暂无有效读数")
                            account.state == "limited" -> {
                                val reset = account.reset?.let { " · ${time(it)} 重置" }.orEmpty()
                                add("$name · 已受限$reset")
                                addWindows(account.windows)
                            }
                            else -> {
                                add(name)
                                if (!addWindows(account.windows)) add("暂无有效读数")
                            }
                        }
                    }
                unavailable -> add("暂时无法读取订阅额度")
                !addWindows(windows) -> add("暂无有效读数")
            }
        }
}

private fun JSONObject.isoTime(field: String): Long? =
    runCatching { OffsetDateTime.parse(nativeText(field)).toInstant().toEpochMilli() }.getOrNull()

private fun JSONObject.quotaWindows(): List<QuotaWindow> {
    val rows = optJSONArray("windows") ?: return emptyList()
    return buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val label = row.nativeText("label").trim()
            val used = (row.opt("used_percent") as? Number)?.toDouble() ?: continue
            if (!used.isFinite() ||
                used < 0 ||
                label.isEmpty() ||
                label.length > 120 ||
                label.any(Char::isISOControl)
            ) {
                continue
            }
            val scope = row.opt("scope") ?: "account"
            if (scope != "account" && scope != "model") continue
            val reset = row.isoTime("resets_at")
            if (reset == null && !row.isNull("resets_at")) continue
            add(QuotaWindow(label, used, reset, scope == "model"))
        }
    }
}

private fun JSONObject.lastQuota(): LastQuota? {
    val asOf = isoTime("as_of") ?: return null
    val expires = isoTime("expires_at") ?: return null
    if (asOf >= expires || opt("reason") !in setOf("throttled", "failed")) return null
    return LastQuota(
        asOf,
        expires,
        isoTime("retry_at"),
        opt("reason") == "throttled",
        quotaWindows(),
    )
}

internal fun JSONObject.providerQuota(
    at: Long = System.currentTimeMillis(),
    fromPicker: Boolean = false,
): ProviderQuota? {
    if (opt("is_user_defined") == true || opt("authenticated") == false) return null
    val raw = optJSONObject("usage") ?: return null
    val pool = raw.optJSONArray("accounts")
    if (pool == null && !raw.isNull("accounts")) return null
    val ids = mutableSetOf<String>()
    val accounts =
        List(pool?.length() ?: 0) { index ->
            val row = pool?.optJSONObject(index) ?: return null
            val id = row.nativeText("id")
            if (id.isBlank() || !ids.add(id)) return null
            val state = row.nativeText("state")
            if (state !in setOf("ready", "limited", "unknown", "unavailable")) return null
            QuotaAccount(
                state,
                row.isoTime("resets_at"),
                if (state == "ready" || state == "limited") row.quotaWindows() else emptyList(),
            )
        }
    val onDemand = !fromPicker && accounts.isEmpty() && raw.opt("on_demand") == true
    val single = accounts.isEmpty() && !onDemand
    val windows = if (single) raw.quotaWindows() else emptyList()
    val last =
        if (single &&
            windows.isEmpty()
        ) {
            raw.optJSONObject("last_known")?.lastQuota()
        } else {
            null
        }
    return ProviderQuota(at, onDemand, raw.opt("unavailable") == true, windows, accounts, last)
}

internal fun JSONObject.pickerQuotas(
    profile: String,
    requested: Set<String>,
): Map<String, ProviderQuota> {
    if (has("profile") && opt("profile") != profile) return emptyMap()
    val rows = optJSONArray("providers") ?: return emptyMap()
    val now = System.currentTimeMillis()
    val seen = mutableSetOf<String>()
    return buildMap {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val slug = row.nativeText("slug")
            if (slug !in requested) continue
            if (!seen.add(slug) ||
                row.has("profile") &&
                row.opt("profile") != profile
            ) {
                return emptyMap()
            }
            row.providerQuota(now, fromPicker = true)?.let { put(slug, it) }
        }
    }
}
