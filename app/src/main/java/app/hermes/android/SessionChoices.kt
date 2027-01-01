package app.hermes.android

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Only project the protocol fields used by these two controls, scoped to this provider's listed models and capability keys. */
internal fun JSONObject.declaredEfforts(models: List<String>): Map<String, List<String>> {
    val capabilities = optJSONObject("capabilities") ?: return emptyMap()
    val candidates = (models + capabilities.keys().asSequence().toList()).distinct()
    return buildMap {
        for (id in candidates) {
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
            val persistent = row.opt("persistent_reasoning") == true
            if (!persistent && allowed.none { it in allowedReasoningEfforts }) continue
            val levels =
                sessionReasoningEfforts.filter { level ->
                    if (level == PERSISTENT_EFFORT) {
                        persistent
                    } else if (level == "none") {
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

/** Captures only models that the server explicitly marks `reasoning: false` (e.g. `moa` or non-reasoning routes). */
internal fun JSONObject.declaredReasoningDisabled(models: List<String>): Set<String> {
    val capabilities = optJSONObject("capabilities") ?: return emptySet()
    val candidates = (models + capabilities.keys().asSequence().toList()).distinct()
    return buildSet {
        for (id in candidates) {
            val row = capabilities.optJSONObject(id) ?: continue
            if (row.opt("reasoning") == false) add(id)
        }
    }
}

internal fun ModelCatalogSnapshot.selectableProviders(): List<DesensitizedModelProvider> {
    val names = providers.groupingBy { it.slug.lowercase() }.eachCount()
    return providers.filter { it.authenticated && it.models.isNotEmpty() && names[it.slug.lowercase()] == 1 }
}

internal fun ModelCatalogSnapshot.resolveProvider(provider: String): DesensitizedModelProvider? {
    val trimmed = provider.trim()
    val exactMatches = providers.filter { it.slug.equals(trimmed, ignoreCase = true) }
    if (exactMatches.isNotEmpty()) {
        return exactMatches.firstOrNull { it.authenticated && it.isCurrent }
            ?: exactMatches.firstOrNull { it.authenticated }
            ?: exactMatches.firstOrNull { it.isCurrent }
            ?: exactMatches.first()
    }
    if (trimmed.isNotEmpty()) {
        val aliasMatches = providers.filter { p -> p.aliases.any { it.equals(trimmed, ignoreCase = true) } }
        aliasMatches.singleOrNull { it.authenticated }?.let { return it }
        aliasMatches.singleOrNull()?.let { return it }
    }
    if (trimmed.lowercase() in setOf("", "auto", "custom")) {
        return providers.firstOrNull { currentProvider.isNotBlank() && it.slug.equals(currentProvider, ignoreCase = true) }
            ?: providers.singleOrNull { it.isCurrent }
    }
    return null
}

internal fun ModelCatalogSnapshot.isReasoningExplicitlyDisabled(
    provider: String,
    model: String,
): Boolean = resolveProvider(provider)?.reasoningDisabledModels?.contains(model) == true

internal fun ModelCatalogSnapshot.effortsFor(
    provider: String,
    model: String,
    defaultWhenSilent: Boolean = false,
): List<String> {
    val resolved = resolveProvider(provider)
    if (resolved != null && model in resolved.reasoningDisabledModels) return emptyList()
    resolved
        ?.efforts
        ?.get(model)
        ?.takeIf { it.isNotEmpty() }
        ?.let { return it }
    // Align with official Hermes v1.0.8 hermes_cli/inventory.py:653: reasoning defaults True when catalog is silent.
    return if (defaultWhenSilent) allowedReasoningEfforts.toList() else emptyList()
}

internal data class DeferredChoice(
    val provider: String,
    val model: String,
    val effort: String? = null,
    val review: ChoiceReview = ChoiceReview.Waiting,
    val selectionId: String = "",
) {
    val menu get() = if (effort == null) SessionMenu.Models else SessionMenu.Reasoning

    fun hint(effortLabel: (String) -> String): String {
        val target =
            if (effort == null) {
                "模型「${shortModelDisplayName(model).take(48)}」"
            } else {
                "思考等级「${effortLabel(effort)}」"
            }
        return when (review) {
            ChoiceReview.Waiting -> "已选$target，等当前任务结束后切换"
            ChoiceReview.Unverified -> "$target 是否生效仍待确认，点此核对"
            ChoiceReview.Different -> "$target 尚未生效，点此重新选择"
        }
    }

    /** A fallback profile model is not a readback of this session's active choice. */
    fun afterRead(
        state: SessionParameterState,
        running: Boolean,
    ): DeferredChoice? {
        if (!state.visible || state.applying || running) return this
        if (state.provider.isBlank() || state.model.isBlank() || effort != null && state.reasoningEffort == null) {
            return copy(review = ChoiceReview.Unverified)
        }
        if (state.model != model || !state.provider.equals(provider, true) || effort != null && state.reasoningEffort != effort) {
            return copy(review = ChoiceReview.Different)
        }
        return null
    }
}

internal enum class ChoiceReview { Waiting, Unverified, Different }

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

/** Only model and reasoning mutations can be deferred by the owner. Other controls require idle. */
internal fun SessionState.choiceAvailable(profile: String): Boolean {
    if (controlsAvailable(profile)) return true
    val turn = live?.takeUnless { it.finished } ?: return false
    val native = turn.native ?: return false
    val connection = native.connection ?: return false
    return botProfile == profile &&
        !sessionId.isNullOrBlank() &&
        hostedRoomKey == null &&
        !directoryViewOnly &&
        !previewUnavailable &&
        !preparingPhonePrompt &&
        observedNative == null &&
        native.canControl &&
        !native.stopping &&
        !native.steering &&
        native.recoveryAction == null &&
        connection.contract == NativeChatContract.SessionAuthority &&
        connection.subscription?.sessionId == sessionId
}

internal fun SessionParameterState.forCatalog(catalog: ModelCatalogSnapshot?): SessionParameterState =
    copy(
        supportedReasoningEfforts =
            when {
                !visible || !canSwitchReasoning -> emptyList()
                catalog == null ->
                    when {
                        supportedReasoningEfforts.isNotEmpty() -> supportedReasoningEfforts
                        reasoningEffort != null -> allowedReasoningEfforts.toList()
                        else -> emptyList()
                    }
                else -> catalog.effortsFor(provider, model, defaultWhenSilent = true)
            },
    )

internal fun SessionParameterState.allowsEffort(level: String?): Boolean =
    visible && canSwitchReasoning && level != null && level in supportedReasoningEfforts

internal fun ModelCatalogSnapshot.offers(
    provider: String,
    model: String,
): Boolean = selectableProviders().any { it.slug.equals(provider, ignoreCase = true) && model in it.models }

internal fun SessionContextSummary.matchesControlRoute(
    previous: SessionParameterState?,
    provider: String,
    activeModel: String,
): Boolean {
    if (!belongsToModel(activeModel)) return false
    if (previous == null) return true
    if (!previous.provider.equals(provider, ignoreCase = true)) return false
    return previous.model == activeModel || (activeModel.isNotBlank() && model == activeModel)
}

/** An attached controls read includes usage. A later usage-only read supersedes only that part of the older reply. */
internal class SessionControlReads {
    private val controls = mutableMapOf<String, Any>()
    private val contexts = mutableStateMapOf<String, Any>()

    fun startControls(
        key: String,
        includesContext: Boolean = true,
    ): Any =
        Any().also { token ->
            val previous = controls.put(key, token)
            if (includesContext) {
                contexts[key] = token
            } else if (previous != null) {
                // Passive session.info reads do not supersede a separate drawer refresh.
                finishContext(key, previous)
            }
        }

    fun contextLoading(key: String): Boolean = key in contexts

    fun finishContext(
        key: String,
        token: Any,
    ) {
        if (currentContext(key, token)) contexts.remove(key)
    }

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

internal fun SessionParameterState.awaitingModelReadback(): SessionParameterState =
    SessionParameterState(
        visible = visible,
        scopeLabel = scopeLabel,
        canSwitchModel = canSwitchModel,
        applying = applying,
    )

internal fun SessionContextSummary.belongsToModel(current: String): Boolean = model.isBlank() || current.isBlank() || model == current

internal val SessionContextSummary.knownUsedTokens: Long?
    get() = usedTokens.takeIf { usageKnown && it >= 0 }

internal val SessionContextSummary.usageFraction: Double?
    get() =
        if (knownUsedTokens != null && maxTokens > 0) {
            (usedTokens.toDouble() / maxTokens.toDouble()).coerceIn(0.0, 1.0)
        } else {
            null
        }

internal val SessionContextSummary.usagePercent: Int?
    get() = usageFraction?.let { (it * 100).roundToInt() }

internal val SessionContextSummary.remainingTokens: Long?
    get() = usageFraction?.let { (maxTokens - usedTokens).coerceAtLeast(0) }
