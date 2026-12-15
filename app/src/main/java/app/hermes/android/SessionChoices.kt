package app.hermes.android

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Only project the protocol fields used by these two controls, scoped to this provider's listed models. */
internal fun JSONObject.declaredEfforts(models: List<String>): Map<String, List<String>> {
    val capabilities = optJSONObject("capabilities") ?: return emptyMap()
    return buildMap {
        for (id in models) {
            val row = capabilities.optJSONObject(id) ?: continue
            if (row.opt("reasoning") != true) continue
            val declared = row.opt("reasoning_efforts")
            val allowed =
                when {
                    declared is JSONArray ->
                        (0 until declared.length()).mapNotNull { declared.opt(it) as? String }.toSet()
                    row.isNull("reasoning_efforts") -> allowedReasoningEfforts
                    else -> continue
                }
            if (allowed.none { it in allowedReasoningEfforts }) continue
            val levels =
                allowedReasoningEfforts.filter { level ->
                    if (level == "none") {
                        val flag = row.opt("can_disable_reasoning")
                        flag == true || row.isNull("can_disable_reasoning") && level in allowed
                    } else {
                        level in allowed
                    }
                }
            if (levels.isNotEmpty()) put(id, levels)
        }
    }
}

internal fun ModelCatalogSnapshot.selectableProviders(): List<DesensitizedModelProvider> {
    val names = providers.groupingBy { it.slug.lowercase() }.eachCount()
    return providers.filter { it.authenticated && it.models.isNotEmpty() && names[it.slug.lowercase()] == 1 }
}

internal fun ModelCatalogSnapshot.effortsFor(
    provider: String,
    model: String,
): List<String> =
    selectableProviders()
        .singleOrNull { it.slug.equals(provider, ignoreCase = true) }
        ?.efforts
        ?.get(model)
        .orEmpty()

internal data class DeferredChoice(
    val provider: String,
    val model: String,
    val effort: String? = null,
) {
    val hint: String
        get() = if (effort == null) "模型已提交，等待下一轮确认" else "思考等级已提交，等待下一轮确认"

    fun confirmedBy(state: SessionParameterState?): Boolean =
        when {
            state == null || !state.visible || state.applying -> false
            model.isEmpty() || state.model != model || !state.provider.equals(provider, ignoreCase = true) -> false
            else -> effort == null || state.reasoningEffort == effort
        }
}

/** A transport-level reply alone is insufficient evidence that a session setting was committed. */
internal fun JSONObject.sessionMutationReceipt(
    profile: String,
    sessionId: String,
    operation: String,
    effort: String? = null,
): Long? {
    fun unverified(): Nothing = throw ApiException("会话操作的结果无法核实，请先刷新", 502, maybeAccepted = true)
    if (opt("session_id") != sessionId ||
        opt("operation") != operation ||
        has("profile") &&
        opt("profile") != profile ||
        has("ok") &&
        opt("ok") != true ||
        !isNull("error") &&
        opt("error") !in listOf("", false)
    ) {
        unverified()
    }
    val status = if (isNull("status")) "" else opt("status") as? String ?: unverified()
    if (operation == "compress" && status == "noop" && isNull("revision")) return null
    if (status !in setOf("", "applied", "ok", "success", "committed") &&
        !(operation == "reasoning" && status == "deferred")
    ) {
        unverified()
    }
    if (operation == "reasoning") {
        val matches = if (effort == null) isNull("effort") else opt("effort") == effort
        if (!has("effort") || !matches) unverified()
    }
    return nativeInteger("revision")?.takeIf { it >= 0 } ?: unverified()
}

internal fun SessionState.controlsAvailable(profile: String): Boolean =
    botProfile == profile &&
        !sessionId.isNullOrBlank() &&
        hostedRoomKey == null &&
        !directoryViewOnly &&
        !previewUnavailable &&
        !preparingPhonePrompt &&
        live?.finished != false &&
        observedNative == null

internal fun SessionParameterState.forCatalog(catalog: ModelCatalogSnapshot?): SessionParameterState =
    copy(
        supportedReasoningEfforts =
            if (visible && canSwitchReasoning) catalog?.effortsFor(provider, model).orEmpty() else emptyList(),
    )

internal fun SessionParameterState.allowsEffort(level: String?): Boolean =
    visible && canSwitchReasoning && level != null && level in supportedReasoningEfforts

internal fun ModelCatalogSnapshot.offers(
    provider: String,
    model: String,
): Boolean = selectableProviders().any { it.slug.equals(provider, ignoreCase = true) && model in it.models }

/** A controls read includes usage. A later usage-only read supersedes only that part of the older reply. */
internal class SessionControlReads {
    private val controls = mutableMapOf<String, Any>()
    private val contexts = mutableMapOf<String, Any>()

    fun startControls(key: String): Any = startContext(key).also { controls[key] = it }

    /** Reopen a failed read once. A new read or a mutation retires the old token. */
    suspend fun loadControls(
        key: String,
        token: Any,
        canOpen: () -> Boolean,
        read: suspend () -> Unit,
    ) {
        fun current() = currentControls(key, token) && canOpen()
        if (!current()) return
        try {
            read()
        } catch (error: Exception) {
            if (!retryableNativeFailure(error) ||
                error is ApiException &&
                error.httpCode in setOf(401, 403) ||
                error is NativeGatewayRpcException &&
                error.reason in setOf("permission_denied", "not_found")
            ) {
                throw error
            }
            if (!current()) return
            delay(400)
            if (current()) read()
        }
    }

    fun startContext(key: String): Any = Any().also { contexts[key] = it }

    fun currentControls(
        key: String,
        token: Any,
    ): Boolean = controls[key] === token

    fun currentContext(
        key: String,
        token: Any,
    ): Boolean = contexts[key] === token

    fun invalidate(key: String) {
        controls.remove(key)
        contexts.remove(key)
    }

    fun clear() {
        controls.clear()
        contexts.clear()
    }
}

internal fun SessionParameterState.afterModelChoice(
    newProvider: String,
    newModel: String,
): SessionParameterState =
    SessionParameterState(
        visible = visible,
        scopeLabel = scopeLabel,
        provider = newProvider.ifBlank { provider },
        model = newModel,
        canSwitchModel = canSwitchModel,
        applying = applying,
    )

internal fun SessionContextSummary.belongsToModel(current: String): Boolean = model.isBlank() || current.isBlank() || model == current

internal val SessionContextSummary.usageFraction: Double?
    get() =
        if (usageKnown && usedTokens >= 0 && maxTokens > 0) {
            (usedTokens.toDouble() / maxTokens.toDouble()).coerceIn(0.0, 1.0)
        } else {
            null
        }

internal val SessionContextSummary.usagePercent: Int?
    get() = usageFraction?.let { (it * 100).roundToInt() }

internal val SessionContextSummary.remainingTokens: Long?
    get() = usageFraction?.let { (maxTokens - usedTokens).coerceAtLeast(0) }
