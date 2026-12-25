package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

private const val LAST_KNOWN_MODEL_STORE_KEY = "last_known_model_snapshot_v1"

/**
 * Lightweight non-secret model snapshot persisted per account and profile for optimistic
 * frame-1 rendering while the live catalog and session parameters verify silently.
 */
@Immutable
internal data class LastKnownModelSnapshot(
    val provider: String,
    val model: String,
    val reasoningEffort: String? = null,
    val supportedEfforts: List<String> = emptyList(),
    val updatedAtEpochMs: Long = 0L,
)

internal interface LastKnownModelSnapshotBacking {
    fun readJson(): String?

    fun writeJson(payload: String?)
}

internal class SharedPrefsLastKnownModelBacking(
    private val prefs: SharedPreferences,
    profile: String = "default",
) : LastKnownModelSnapshotBacking {
    private val key =
        if (profile == "default") {
            LAST_KNOWN_MODEL_STORE_KEY
        } else {
            "$LAST_KNOWN_MODEL_STORE_KEY.$profile"
        }

    override fun readJson(): String? = prefs.getString(key, null)

    override fun writeJson(payload: String?) {
        val editor = prefs.edit()
        if (payload == null) editor.remove(key) else editor.putString(key, payload)
        editor.apply()
    }
}

internal class InMemoryLastKnownModelBacking : LastKnownModelSnapshotBacking {
    @Volatile
    private var payload: String? = null

    override fun readJson(): String? = payload

    override fun writeJson(payload: String?) {
        this.payload = payload
    }
}

/**
 * Stores only public display metadata (`provider`, `model`, `reasoningEffort`, `supportedEfforts`)
 * scoped per account via [Context.accountPreferences]. Never stores endpoints, tokens, or secrets.
 */
internal class LastKnownModelSnapshotStore(
    private val backing: LastKnownModelSnapshotBacking,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    constructor(
        context: Context,
        accountKey: String,
        profile: String = "default",
    ) : this(
        SharedPrefsLastKnownModelBacking(
            context.applicationContext.accountPreferences("last_known_model_snapshot", accountKey),
            profile,
        ),
    )

    private val lock = Any()

    fun get(): LastKnownModelSnapshot? =
        synchronized(lock) {
            val raw = backing.readJson() ?: return null
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val model = root.optString("model").trim()
            if (model.isEmpty() || "://" in model || model.any(Char::isISOControl)) return null
            val provider = root.optString("provider").trim().lowercase()
            val effortsArray = root.optJSONArray("supported_efforts")
            val efforts =
                buildList {
                    if (effortsArray != null) {
                        for (i in 0 until effortsArray.length()) {
                            val normalized = ModelPreferencesStore.normalizeReasoningEffort(effortsArray.optString(i))
                            if (normalized != null && normalized !in this) add(normalized)
                        }
                    }
                }
            val effort =
                ModelPreferencesStore
                    .normalizeReasoningEffort(root.opt("reasoning_effort") as? String)
                    ?.takeIf { efforts.isEmpty() || it in efforts }
            val updatedAt = (root.opt("updated_at") as? Number)?.toLong() ?: 0L
            LastKnownModelSnapshot(
                provider = provider,
                model = model,
                reasoningEffort = effort,
                supportedEfforts = efforts,
                updatedAtEpochMs = updatedAt,
            )
        }

    fun save(
        provider: String,
        model: String,
        reasoningEffort: String? = null,
        supportedEfforts: Collection<String> = emptyList(),
    ): LastKnownModelSnapshot? =
        synchronized(lock) {
            val cleanModel = model.trim()
            if (cleanModel.isEmpty() || "://" in cleanModel || cleanModel.any(Char::isISOControl)) return null
            val cleanProvider = provider.trim().lowercase()
            val normalizedEfforts =
                supportedEfforts
                    .mapNotNull { ModelPreferencesStore.normalizeReasoningEffort(it) }
                    .distinct()
            val normalizedEffort =
                ModelPreferencesStore
                    .normalizeReasoningEffort(reasoningEffort)
                    ?.takeIf { normalizedEfforts.isEmpty() || it in normalizedEfforts }
            val snapshot =
                LastKnownModelSnapshot(
                    provider = cleanProvider,
                    model = cleanModel,
                    reasoningEffort = normalizedEffort,
                    supportedEfforts = normalizedEfforts,
                    updatedAtEpochMs = clock(),
                )
            val json =
                JSONObject()
                    .put("version", 1)
                    .put("provider", snapshot.provider)
                    .put("model", snapshot.model)
                    .put("updated_at", snapshot.updatedAtEpochMs)
                    .put("supported_efforts", JSONArray(snapshot.supportedEfforts))
            if (snapshot.reasoningEffort != null) {
                json.put("reasoning_effort", snapshot.reasoningEffort)
            }
            backing.writeJson(json.toString())
            snapshot
        }

    fun clear() {
        synchronized(lock) {
            backing.writeJson(null)
        }
    }
}

internal fun LastKnownModelSnapshot.toOptimisticParameters(
    canSwitchModel: Boolean = false,
    canSwitchReasoning: Boolean = false,
): SessionParameterState =
    SessionParameterState(
        visible = true,
        provider = provider,
        model = model,
        canSwitchModel = canSwitchModel,
        reasoningEffort = reasoningEffort,
        supportedReasoningEfforts = supportedEfforts,
        canSwitchReasoning = canSwitchReasoning && supportedEfforts.isNotEmpty(),
        modelIssue = null,
        reasoningIssue = null,
    )

internal fun LastKnownModelSnapshotStore.readAsParameters(): SessionParameterState? = get()?.toOptimisticParameters()
