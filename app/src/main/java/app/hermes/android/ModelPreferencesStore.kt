package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.util.Locale
import kotlin.math.floor

internal val MODEL_PREF_REASONING_EFFORTS: List<String> =
    listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", PERSISTENT_EFFORT)

internal val MODEL_PREF_FAST_MODES: List<String> =
    listOf("normal", "fast", "auto", "cold", "ultrafast")

internal const val MAX_MODEL_USAGE_MULTIPLIER = 100_000.0
private const val MAX_REMEMBERED_MODELS = 256
private const val STORE_KEY = "remembered_model_prefs_v1"

@Immutable
internal data class ModelRememberedPrefs(
    val provider: String,
    val model: String,
    val reasoningEffort: String? = null,
    val fastMode: String? = null,
    val updatedAtEpochMs: Long = 0L,
)

@Immutable
internal data class RestoredModelSelection(
    val reasoningEffort: String?,
    val fastMode: String?,
    val restoredReasoning: Boolean,
    val restoredFastMode: Boolean,
)

internal interface ModelPreferencesBacking {
    fun readJson(): String?

    fun writeJson(payload: String?)
}

internal class SharedPrefsModelBacking(
    private val prefs: SharedPreferences,
    profile: String = "default",
) : ModelPreferencesBacking {
    // Preserve the original on-device store for the default Bot. Never inherit its
    // credentials or parameter choices into another profile with matching model IDs.
    private val key = if (profile == "default") STORE_KEY else "$STORE_KEY.$profile"

    override fun readJson(): String? = prefs.getString(key, null)

    override fun writeJson(payload: String?) {
        val editor = prefs.edit()
        if (payload == null) editor.remove(key) else editor.putString(key, payload)
        editor.apply()
    }
}

internal class InMemoryModelPreferencesBacking : ModelPreferencesBacking {
    @Volatile
    private var payload: String? = null

    override fun readJson(): String? = payload

    override fun writeJson(payload: String?) {
        this.payload = payload
    }
}

/**
 * Remembers per-model reasoning effort (`none|minimal|low|medium|high|xhigh|max|ultra|persistent`)
 * and fast mode (`normal|fast|auto|cold|ultrafast`), restoring them automatically when switching
 * back to a previously configured model. Scoped per account via [Context.accountPreferences].
 */
internal class ModelPreferencesStore(
    private val backing: ModelPreferencesBacking,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    constructor(
        context: Context,
        accountKey: String,
        profile: String = "default",
    ) : this(SharedPrefsModelBacking(context.applicationContext.accountPreferences("model_advanced_prefs", accountKey), profile))

    private val lock = Any()

    fun get(
        provider: String,
        model: String,
    ): ModelRememberedPrefs? =
        synchronized(lock) {
            val key = canonicalKey(provider, model) ?: return null
            readAllLocked()[key]
        }

    fun listAll(): List<ModelRememberedPrefs> =
        synchronized(lock) {
            readAllLocked().values.sortedByDescending { it.updatedAtEpochMs }
        }

    fun rememberReasoningEffort(
        provider: String,
        model: String,
        effort: String?,
    ): ModelRememberedPrefs? =
        synchronized(lock) {
            val normalizedEffort = normalizeReasoningEffort(effort)
            if (effort != null && normalizedEffort == null) {
                throw IllegalArgumentException("无效的思考等级：$effort")
            }
            updateLocked(provider, model) { existing ->
                existing.copy(reasoningEffort = normalizedEffort, updatedAtEpochMs = clock())
            }
        }

    fun rememberFastMode(
        provider: String,
        model: String,
        mode: String?,
    ): ModelRememberedPrefs? =
        synchronized(lock) {
            val normalizedMode = normalizeFastMode(mode)
            if (mode != null && normalizedMode == null) {
                throw IllegalArgumentException("无效的加速模式：$mode")
            }
            updateLocked(provider, model) { existing ->
                existing.copy(fastMode = normalizedMode, updatedAtEpochMs = clock())
            }
        }

    fun rememberBoth(
        provider: String,
        model: String,
        effort: String?,
        fastMode: String?,
    ): ModelRememberedPrefs? =
        synchronized(lock) {
            val normalizedEffort = normalizeReasoningEffort(effort)
            if (effort != null && normalizedEffort == null) {
                throw IllegalArgumentException("无效的思考等级：$effort")
            }
            val normalizedMode = normalizeFastMode(fastMode)
            if (fastMode != null && normalizedMode == null) {
                throw IllegalArgumentException("无效的加速模式：$fastMode")
            }
            updateLocked(provider, model) { existing ->
                existing.copy(
                    reasoningEffort = normalizedEffort,
                    fastMode = normalizedMode,
                    updatedAtEpochMs = clock(),
                )
            }
        }

    /**
     * Automatically restores remembered reasoning effort and fast mode when switching back to a model,
     * falling back safely when a previously remembered level is not supported by the target route.
     */
    fun restoreForModel(
        provider: String,
        model: String,
        supportedEfforts: Collection<String> = emptyList(),
        supportedFastModes: Collection<String> = emptyList(),
        fallbackEffort: String? = null,
        fallbackFastMode: String? = null,
    ): RestoredModelSelection {
        val saved = get(provider, model)
        val allowedEfforts = supportedEfforts.mapNotNullTo(mutableSetOf()) { normalizeReasoningEffort(it) }
        val allowedFast = supportedFastModes.mapNotNullTo(mutableSetOf()) { normalizeFastMode(it) }

        val rememberedEffort =
            saved?.reasoningEffort?.takeIf { it in allowedEfforts }
        val resolvedEffort =
            rememberedEffort
                ?: normalizeReasoningEffort(fallbackEffort)?.takeIf { it in allowedEfforts }

        val rememberedFast =
            saved?.fastMode?.takeIf { it in allowedFast }
        val resolvedFast =
            rememberedFast
                ?: normalizeFastMode(fallbackFastMode)?.takeIf { it in allowedFast }

        return RestoredModelSelection(
            reasoningEffort = resolvedEffort,
            fastMode = resolvedFast,
            restoredReasoning = rememberedEffort != null,
            restoredFastMode = rememberedFast != null,
        )
    }

    fun clearModel(
        provider: String,
        model: String,
    ) {
        synchronized(lock) {
            val key = canonicalKey(provider, model) ?: return
            val map = readAllLocked()
            if (map.remove(key) != null) writeAllLocked(map)
        }
    }

    fun clearAll() {
        synchronized(lock) {
            backing.writeJson(null)
        }
    }

    private fun updateLocked(
        provider: String,
        model: String,
        transform: (ModelRememberedPrefs) -> ModelRememberedPrefs,
    ): ModelRememberedPrefs? {
        val cleanProvider = provider.trim().lowercase()
        val cleanModel = model.trim()
        val key = canonicalKey(cleanProvider, cleanModel) ?: return null
        val map = readAllLocked()
        val base =
            map[key] ?: ModelRememberedPrefs(
                provider = cleanProvider,
                model = cleanModel,
            )
        val next = transform(base)
        if (next.reasoningEffort == null && next.fastMode == null) {
            map.remove(key)
            writeAllLocked(map)
            return null
        }
        map[key] = next
        trimToCapacityLocked(map)
        writeAllLocked(map)
        return next
    }

    private fun trimToCapacityLocked(map: LinkedHashMap<String, ModelRememberedPrefs>) {
        if (map.size <= MAX_REMEMBERED_MODELS) return
        val keep =
            map.entries
                .sortedByDescending { it.value.updatedAtEpochMs }
                .take(MAX_REMEMBERED_MODELS)
                .map { it.key }
                .toSet()
        map.keys.retainAll(keep)
    }

    private fun readAllLocked(): LinkedHashMap<String, ModelRememberedPrefs> {
        val raw = backing.readJson() ?: return linkedMapOf()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return linkedMapOf()
        val items = root.optJSONObject("models") ?: return linkedMapOf()
        val result = linkedMapOf<String, ModelRememberedPrefs>()
        for (key in items.keys()) {
            val row = items.optJSONObject(key) ?: continue
            val provider = row.optString("provider").trim().lowercase()
            val model = row.optString("model").trim()
            if (model.isEmpty()) continue
            val effort = normalizeReasoningEffort(row.opt("reasoning_effort") as? String)
            val fast = normalizeFastMode(row.opt("fast_mode") as? String)
            if (effort == null && fast == null) continue
            val updatedAt = (row.opt("updated_at") as? Number)?.toLong() ?: 0L
            val canonical = canonicalKey(provider, model) ?: continue
            result[canonical] =
                ModelRememberedPrefs(
                    provider = provider,
                    model = model,
                    reasoningEffort = effort,
                    fastMode = fast,
                    updatedAtEpochMs = updatedAt,
                )
        }
        return result
    }

    private fun writeAllLocked(map: Map<String, ModelRememberedPrefs>) {
        if (map.isEmpty()) {
            backing.writeJson(null)
            return
        }
        val models = JSONObject()
        for ((key, pref) in map) {
            val row =
                JSONObject()
                    .put("provider", pref.provider)
                    .put("model", pref.model)
                    .put("updated_at", pref.updatedAtEpochMs)
            if (pref.reasoningEffort != null) row.put("reasoning_effort", pref.reasoningEffort)
            if (pref.fastMode != null) row.put("fast_mode", pref.fastMode)
            models.put(key, row)
        }
        backing.writeJson(JSONObject().put("version", 1).put("models", models).toString())
    }

    companion object {
        fun canonicalKey(
            provider: String,
            model: String,
        ): String? {
            val cleanModel = model.trim()
            if (cleanModel.isEmpty()) return null
            val cleanProvider = provider.trim().lowercase()
            return "${cleanProvider.length}:$cleanProvider$cleanModel"
        }

        fun normalizeReasoningEffort(raw: String?): String? {
            val value = raw?.trim()?.lowercase() ?: return null
            return value.takeIf { it in MODEL_PREF_REASONING_EFFORTS }
        }

        fun normalizeFastMode(raw: String?): String? {
            val value = raw?.trim()?.lowercase() ?: return null
            return value.takeIf { it in MODEL_PREF_FAST_MODES }
        }
    }
}

internal fun fastModeLabel(mode: String?): String =
    when (mode?.trim()?.lowercase()) {
        null, "" -> "默认"
        "normal" -> "标准"
        "fast" -> "快速"
        "auto" -> "自动"
        "cold" -> "低价慢速"
        "ultrafast" -> "极速"
        else -> mode.trim()
    }

/**
 * Display formatters for model context windows, token pricing, and Nous usage multipliers.
 * Matches upstream `hermes_cli/model_picker_usage.py` semantics (never renders 0/$0 for missing data,
 * never tags subscription-billed rows as "Free").
 */
internal object ModelDisplayFormatters {
    fun formatContextWindow(tokens: Long?): String {
        if (tokens == null || tokens <= 0L) return "未知"
        return when {
            tokens >= 1_000_000L -> {
                val binaryM = tokens / 1_048_576.0
                if (tokens % 1_048_576L == 0L) {
                    "${tokens / 1_048_576L}M"
                } else {
                    val decimalM = tokens / 1_000_000.0
                    val value = if (binaryM == floor(binaryM) && tokens >= 1_048_576L) binaryM else decimalM
                    formatCompactDecimal(value) + "M"
                }
            }
            tokens >= 1_000L -> {
                when {
                    tokens % 1_024L == 0L && (tokens / 1_024L) in setOf(4L, 8L, 16L, 32L, 64L, 128L, 256L, 512L) ->
                        "${tokens / 1_024L}K"
                    tokens % 1_000L == 0L -> "${tokens / 1_000L}K"
                    else -> formatCompactDecimal(tokens / 1_000.0) + "K"
                }
            }
            else -> tokens.toString()
        }
    }

    fun formatContextOverrideSummary(
        autoContextLength: Long,
        configContextLength: Long,
        effectiveContextLength: Long,
    ): String {
        val effectiveText = formatContextWindow(effectiveContextLength.takeIf { it > 0L })
        val autoText = formatContextWindow(autoContextLength.takeIf { it > 0L })
        return when {
            configContextLength > 0L && autoContextLength > 0L ->
                "已覆盖 ${formatContextWindow(configContextLength)}（自动检测 $autoText）"
            configContextLength > 0L -> "已覆盖 ${formatContextWindow(configContextLength)}"
            autoContextLength > 0L -> "自动检测 $autoText"
            effectiveContextLength > 0L -> "生效上限 $effectiveText"
            else -> "上下文上限未知"
        }
    }

    fun formatTokenPricePerMillion(usdPerMillion: Double?): String {
        if (usdPerMillion == null || !usdPerMillion.isFinite() || usdPerMillion < 0.0) return ""
        if (usdPerMillion == 0.0) return "$0"
        return when {
            usdPerMillion >= 10.0 -> "$" + formatCompactDecimal(usdPerMillion, decimals = 2)
            usdPerMillion >= 0.01 -> "$" + formatCompactDecimal(usdPerMillion, decimals = 3)
            else -> "<$0.01"
        }
    }

    fun formatTokenPricing(
        inputPerMillion: Double?,
        outputPerMillion: Double?,
        cacheReadPerMillion: Double? = null,
        isFree: Boolean = false,
        subscriptionBilled: Boolean = false,
    ): String {
        if (subscriptionBilled) return "订阅包含"
        if (isFree) return "免费"
        val inputText = formatTokenPricePerMillion(inputPerMillion)
        val outputText = formatTokenPricePerMillion(outputPerMillion)
        if (inputText.isEmpty() && outputText.isEmpty()) return ""
        val base =
            when {
                inputText.isNotEmpty() && outputText.isNotEmpty() -> "$inputText / $outputText / 1M"
                inputText.isNotEmpty() -> "输入 $inputText / 1M"
                else -> "输出 $outputText / 1M"
            }
        val cacheText = formatTokenPricePerMillion(cacheReadPerMillion)
        return if (cacheText.isNotEmpty()) "$base · 缓存 $cacheText" else base
    }

    fun parseUsageMultiplier(raw: Any?): Double? {
        if (raw is Boolean || raw !is Number) return null
        val value = raw.toDouble()
        return value.takeIf { it.isFinite() && it > 0.0 && it <= MAX_MODEL_USAGE_MULTIPLIER }
    }

    /** Exact twin of upstream `hermes_cli/model_picker_usage.py::format_usage_multiplier`. */
    fun formatUsageMultiplier(value: Double): String {
        if (!value.isFinite() || value <= 0.0 || value > MAX_MODEL_USAGE_MULTIPLIER) return ""
        if (value < 0.1) return "<0.1×"
        val rounded =
            if (value == floor(value)) {
                value.toLong().toString()
            } else {
                val halfUp = floor(value * 10.0 + 0.5) / 10.0
                if (halfUp == floor(halfUp)) {
                    halfUp.toLong().toString()
                } else {
                    String.format(Locale.US, "%.1f", halfUp)
                }
            }
        return "$rounded×"
    }

    fun formatUsageChip(
        multiplier: Double?,
        isFree: Boolean = false,
        subscriptionBilled: Boolean = false,
    ): String {
        if (subscriptionBilled) return ""
        if (isFree) return "免费"
        return multiplier?.let(::formatUsageMultiplier).orEmpty()
    }

    fun formatUsageBasisLine(basisModelName: String?): String {
        val clean = basisModelName?.trim().orEmpty()
        return if (clean.isEmpty()) "" else "1× = $clean 计费基准"
    }

    private fun formatCompactDecimal(
        value: Double,
        decimals: Int = 1,
    ): String {
        val formatted = String.format(Locale.US, "%.${decimals}f", value)
        return formatted.trimEnd('0').trimEnd('.')
    }
}
