package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

@Immutable
internal data class OnboardingSnapshot(
    val scopeKey: String,
    val completed: Boolean = false,
    val skipped: Boolean = false,
    val currentStep: OnboardingStep = OnboardingStep.WELCOME_CONNECTION,
    val completedSteps: Set<OnboardingStep> = emptySet(),
    val selectedConnection: OnboardingConnectionChoice? = null,
    val selectedAgentName: String = "Hermes",
    val selectedPresetId: String = ThemePresetCatalog.windowLight.id,
    val selectedAccent: AccentSelection = AccentSelection.ThemeDefault,
    val remoteRunId: String? = null,
    val localRevision: Long = 0L,
    val seenCueIds: Set<String> = emptySet(),
    val dismissedCueIds: Set<String> = emptySet(),
    val lastSeenVersionCode: Int = 0,
    val replaying: Boolean = false,
) {
    val shouldShowInitialFlow: Boolean
        get() = replaying || (!completed && !skipped)
}

/**
 * Multi-account/server scoped persistence for Section X Onboarding & Feature Discovery.
 *
 * Guarantees:
 * - Slow/stale remote `onboarding.state` responses never overwrite newer local skip/completion.
 * - Contextual cues never fire while initial onboarding is active.
 * - What's New only fires on version upgrades (`lastSeenVersionCode in 1 until currentVersionCode`).
 * - Every cue and the full onboarding tour can be skipped, dismissed, or replayed cleanly.
 */
internal class OnboardingStore(
    private val prefs: SharedPreferences,
    private val scopeKey: String = "default",
) {
    private val storageKey = "onboarding_state_v1:$scopeKey"
    private val _state = MutableStateFlow(load())
    val state: StateFlow<OnboardingSnapshot> = _state.asStateFlow()

    @Synchronized
    fun selectConnection(choice: OnboardingConnectionChoice) {
        update { it.copy(selectedConnection = choice) }
    }

    @Synchronized
    fun updateAgentName(name: String) {
        val cleaned = name.trim().take(48).ifEmpty { "Hermes" }
        update { it.copy(selectedAgentName = cleaned) }
    }

    @Synchronized
    fun updateThemeChoice(
        presetId: String,
        accent: AccentSelection,
    ) {
        update { it.copy(selectedPresetId = presetId, selectedAccent = accent) }
    }

    @Synchronized
    fun advanceStep(currentVersionCode: Int = 0) {
        update { snap ->
            val marked = snap.completedSteps + snap.currentStep
            val next = snap.currentStep.next()
            if (next == null) {
                snap.copy(
                    completed = true,
                    skipped = false,
                    replaying = false,
                    completedSteps = marked,
                    lastSeenVersionCode = maxOf(snap.lastSeenVersionCode, currentVersionCode),
                )
            } else {
                snap.copy(currentStep = next, completedSteps = marked)
            }
        }
    }

    @Synchronized
    fun previousStep() {
        update { snap ->
            val prev = snap.currentStep.previous() ?: snap.currentStep
            snap.copy(currentStep = prev)
        }
    }

    @Synchronized
    fun goToStep(step: OnboardingStep) {
        update { it.copy(currentStep = step) }
    }

    @Synchronized
    fun completeOnboarding(currentVersionCode: Int = 0) {
        update { snap ->
            snap.copy(
                completed = true,
                skipped = false,
                replaying = false,
                completedSteps = snap.completedSteps + snap.currentStep,
                lastSeenVersionCode = maxOf(snap.lastSeenVersionCode, currentVersionCode),
            )
        }
    }

    @Synchronized
    fun skipOnboarding(currentVersionCode: Int = 0) {
        update { snap ->
            if (snap.completed && snap.replaying) {
                snap.copy(
                    replaying = false,
                    lastSeenVersionCode = maxOf(snap.lastSeenVersionCode, currentVersionCode),
                )
            } else {
                snap.copy(
                    skipped = true,
                    replaying = false,
                    lastSeenVersionCode = maxOf(snap.lastSeenVersionCode, currentVersionCode),
                )
            }
        }
    }

    @Synchronized
    fun replayOnboarding() {
        update { snap ->
            snap.copy(
                replaying = true,
                currentStep = OnboardingStep.WELCOME_CONNECTION,
            )
        }
    }

    @Synchronized
    fun dismissReplay() {
        update { it.copy(replaying = false) }
    }

    /**
     * Reconciles remote `onboarding.state` only if [capturedRevision] matches [OnboardingSnapshot.localRevision].
     * Prevents slow network responses from clobbering newer local user decisions.
     */
    @Synchronized
    fun reconcileRemote(
        remote: RemoteOnboardingState,
        capturedRevision: Long,
    ): Boolean {
        val current = _state.value
        if (current.localRevision != capturedRevision) return false
        val mergedCompleted = current.completed || remote.completed
        val mergedSkipped = if (mergedCompleted) false else (current.skipped || remote.skipped)
        val mergedStep =
            if (!mergedCompleted && !mergedSkipped && remote.currentBeat != null) {
                OnboardingStep.fromId(remote.currentBeat)
            } else {
                current.currentStep
            }
        update(bumpRevision = false) { snap ->
            snap.copy(
                completed = mergedCompleted,
                skipped = mergedSkipped,
                currentStep = mergedStep,
                remoteRunId = remote.activeRunId ?: snap.remoteRunId,
                selectedPresetId = remote.selectedThemeId ?: snap.selectedPresetId,
                selectedAccent = remote.selectedAccent?.let(AccentSelection::decode) ?: snap.selectedAccent,
            )
        }
        return true
    }

    @Synchronized
    fun markCueSeen(cueId: String) {
        update { it.copy(seenCueIds = it.seenCueIds + cueId) }
    }

    @Synchronized
    fun dismissCue(cueId: String) {
        update { it.copy(seenCueIds = it.seenCueIds + cueId, dismissedCueIds = it.dismissedCueIds + cueId) }
    }

    @Synchronized
    fun replayAllDiscovery() {
        update { it.copy(seenCueIds = emptySet(), dismissedCueIds = emptySet()) }
    }

    @Synchronized
    fun markWhatsNewSeen(versionCode: Int) {
        update { it.copy(lastSeenVersionCode = maxOf(it.lastSeenVersionCode, versionCode)) }
    }

    /**
     * Returns the next eligible progressive discovery cue for [scene], or `null` if:
     * - initial onboarding is still active (never clash with onboarding), or
     * - all cues for [scene] were already seen or dismissed.
     */
    fun nextCueForScene(scene: FeatureScene): DiscoveryCue? {
        val snap = _state.value
        if (snap.shouldShowInitialFlow) return null
        return FeatureDiscoveryCatalog
            .cuesFor(scene)
            .firstOrNull { cue -> cue.id !in snap.seenCueIds && cue.id !in snap.dismissedCueIds }
    }

    /**
     * Returns true ONLY when an existing user upgrades to a newer version code (`lastSeen in 1 until current`).
     * Never fires on a brand-new install before onboarding finishes.
     */
    fun shouldShowWhatsNew(currentVersionCode: Int): Boolean {
        val snap = _state.value
        if (snap.shouldShowInitialFlow) return false
        return snap.lastSeenVersionCode in 1 until currentVersionCode
    }

    private fun update(
        bumpRevision: Boolean = true,
        transform: (OnboardingSnapshot) -> OnboardingSnapshot,
    ) {
        val prev = _state.value
        val nextBase = transform(prev)
        val next = if (bumpRevision) nextBase.copy(localRevision = prev.localRevision + 1L) else nextBase
        persist(next)
        _state.value = next
    }

    private fun persist(snapshot: OnboardingSnapshot) {
        val json =
            JSONObject()
                .put("completed", snapshot.completed)
                .put("skipped", snapshot.skipped)
                .put("currentStep", snapshot.currentStep.id)
                .put("completedSteps", JSONArray(snapshot.completedSteps.map { it.id }))
                .put("selectedAgentName", snapshot.selectedAgentName)
                .put("selectedPresetId", snapshot.selectedPresetId)
                .put("selectedAccent", snapshot.selectedAccent.encode())
                .put("localRevision", snapshot.localRevision)
                .put("seenCueIds", JSONArray(snapshot.seenCueIds.sorted()))
                .put("dismissedCueIds", JSONArray(snapshot.dismissedCueIds.sorted()))
                .put("lastSeenVersionCode", snapshot.lastSeenVersionCode)
        snapshot.selectedConnection?.let { json.put("selectedConnection", it.id) }
        snapshot.remoteRunId?.let { json.put("remoteRunId", it) }
        prefs.edit().putString(storageKey, json.toString()).commit()
    }

    private fun load(): OnboardingSnapshot {
        val raw = prefs.getString(storageKey, null) ?: return OnboardingSnapshot(scopeKey = scopeKey)
        return runCatching {
            val obj = JSONObject(raw)
            val completedSteps =
                buildSet {
                    val arr = obj.optJSONArray("completedSteps") ?: JSONArray()
                    for (i in 0 until arr.length()) add(OnboardingStep.fromId(arr.optString(i)))
                }
            val seen =
                buildSet {
                    val arr = obj.optJSONArray("seenCueIds") ?: JSONArray()
                    for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotEmpty() }?.let(::add)
                }
            val dismissed =
                buildSet {
                    val arr = obj.optJSONArray("dismissedCueIds") ?: JSONArray()
                    for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotEmpty() }?.let(::add)
                }
            OnboardingSnapshot(
                scopeKey = scopeKey,
                completed = obj.optBoolean("completed", false),
                skipped = obj.optBoolean("skipped", false),
                currentStep = OnboardingStep.fromId(obj.optString("currentStep")),
                completedSteps = completedSteps,
                selectedConnection = OnboardingConnectionChoice.fromId(obj.optString("selectedConnection").takeIf { it.isNotEmpty() }),
                selectedAgentName = obj.optString("selectedAgentName", "Hermes").ifBlank { "Hermes" },
                selectedPresetId = obj.optString("selectedPresetId", ThemePresetCatalog.windowLight.id),
                selectedAccent = AccentSelection.decode(obj.optString("selectedAccent", "default")),
                remoteRunId = obj.optString("remoteRunId", "").takeIf { it.isNotEmpty() },
                localRevision = obj.optLong("localRevision", 0L),
                seenCueIds = seen,
                dismissedCueIds = dismissed,
                lastSeenVersionCode = obj.optInt("lastSeenVersionCode", 0),
                replaying = false,
            )
        }.getOrDefault(OnboardingSnapshot(scopeKey = scopeKey))
    }

    companion object {
        private const val PREFS_NAME = "mo_onboarding_v1"

        fun create(
            context: Context,
            scopeKey: String = "default",
        ): OnboardingStore =
            OnboardingStore(
                prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                scopeKey = scopeKey,
            )
    }
}
