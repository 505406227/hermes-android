package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Manual advanced preferences persist per profile. A temporary choice stays in this
 * conversation, even when the same account uses two drafts on the same model. */
internal class SessionModelPreferences(
    val defaults: ModelPreferencesStore,
    val profile: String,
    val sid: String?,
    val slot: String,
    val epoch: Pair<Long, Long>,
    val sessionEpoch: Long,
) {
    private val overrides = ModelPreferencesStore(InMemoryModelPreferencesBacking())
    var recent by mutableStateOf<List<String>>(emptyList())
        private set

    fun selected(
        provider: String,
        model: String,
        effort: String? = null,
        tier: String? = null,
    ) {
        if (provider.isBlank() || model.isBlank()) return
        val key = modelFavoriteKey(provider, model)
        recent = (listOf(key) + recent.filterNot { it == key }).take(20)
        if (effort in sessionReasoningEfforts) overrides.rememberReasoningEffort(provider, model, effort)
        if (tier in allowedServiceTiers) overrides.rememberFastMode(provider, model, tier)
    }

    /** Absence of advertised capabilities is never permission to set arbitrary fields. */
    fun restore(
        provider: String,
        model: String,
        efforts: Collection<String> = emptyList(),
        tiers: Collection<String> = emptyList(),
    ): RestoredModelSelection {
        val saved = defaults.restoreForModel(provider, model, efforts, tiers)
        return overrides.restoreForModel(
            provider,
            model,
            efforts,
            tiers,
            fallbackEffort = saved.reasoningEffort,
            fallbackFastMode = saved.fastMode,
        )
    }

    fun labels(): Map<String, String> {
        val defaultsByKey =
            defaults
                .listAll()
                .filter { it.provider.isNotBlank() }
                .associateBy { modelFavoriteKey(it.provider, it.model) }
        val overridesByKey = overrides.listAll().associateBy { modelFavoriteKey(it.provider, it.model) }
        return (defaultsByKey.keys + overridesByKey.keys).associateWith { key ->
            val effort = overridesByKey[key]?.reasoningEffort ?: defaultsByKey[key]?.reasoningEffort
            val tier = overridesByKey[key]?.fastMode ?: defaultsByKey[key]?.fastMode
            listOfNotNull(effort?.let { "思考 ${reasoningEffortLabel(it)}" }, tier?.let(::fastModeLabel)).joinToString(" · ")
        }
    }
}

/** Restore only as part of the original, non-deferred selection on its still-open
 * connection. The read-only recovery flow never invokes this function. */
internal suspend fun SessionControlClient.restoreSelectedModelSettings(
    connection: NativeGatewayConnection,
    connectionGeneration: Long,
    profile: String,
    sid: String,
    model: SessionModelApplied,
    wanted: RestoredModelSelection,
    beforeSend: () -> Unit,
): Boolean {
    if (wanted.reasoningEffort == null && wanted.fastMode == null) return true
    beforeSend()
    val current = attachNative(connection, sid, requestId = "", beforeSend = beforeSend)
    val (provider, id) = extractSessionModelAndProvider(current.snapshot)
    if (current.sessionId != sid ||
        current.contract != NativeChatContract.SessionAuthority ||
        current.snapshot.opt("running") == true ||
        !provider.equals(model.provider, true) ||
        id != model.model
    ) {
        return false
    }
    beforeSend()

    // The server can change a model's valid tiers independently of its catalog.
    val tier = wanted.fastMode
    var complete = true
    if (tier != null) {
        val state = readServiceTier(connection, profile, sid, id, connectionGeneration, beforeSend)
        val actual = (state as? CachedProbeResult.Available)?.value
        if (actual == null || tier !in actual.options) {
            complete = false
        } else if (normalizeServiceTierForUi(actual.value) != tier) {
            beforeSend()
            val reply =
                setServiceTier(
                    connection,
                    profile,
                    sid,
                    id,
                    tier,
                    actual.options,
                    connectionGeneration,
                    beforeSend,
                )
            if (reply !is SessionMutationOutcome.Applied ||
                reply.deferred ||
                normalizeServiceTierForUi(reply.value.value) != tier
            ) {
                return false
            }
        }
    }
    val effort = wanted.reasoningEffort ?: return complete
    beforeSend()
    val reading = readReasoningEffort(connection, profile, sid, connectionGeneration, beforeSend)
    if (reading !is CachedProbeResult.Available) return false
    if (reading.value == effort) return complete

    val version = fetchMutationSnapshot(profile, sid, beforeSend)
    if (!version.exists || model.revision == null || version.runtimeRevision != model.revision) return false
    beforeSend()
    val reply =
        mutateReasoningEffort(
            connection = connection,
            profile = profile,
            sessionId = sid,
            expectedRevision = version.runtimeRevision,
            expectedGeneration = version.runtimeGeneration,
            effort = effort,
            beforeSend = beforeSend,
        )
    if (reply !is SessionMutationOutcome.Applied || reply.deferred || reply.value) return false
    beforeSend()
    val readback = readReasoningEffort(connection, profile, sid, connectionGeneration, beforeSend)
    return complete && readback is CachedProbeResult.Available && readback.value == effort
}
