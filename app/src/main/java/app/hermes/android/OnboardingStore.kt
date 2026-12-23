package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Persist only preferences and acknowledgement. Never persist a pending prompt, its target or the user's input. */
@Immutable
internal data class OnboardingSnapshot(
    val hintsEnabled: Boolean = true,
    val seenCueIds: Set<String> = emptySet(),
    val dismissedCueIds: Set<String> = emptySet(),
    val masteredCueIds: Set<String> = emptySet(),
    val lastHintAtMillis: Long = 0L,
    val lastSeenVersionCode: Int = 0,
) {
    fun permits(
        cue: GuidanceCue,
        now: Long,
    ): Boolean =
        hintsEnabled &&
            cue.id !in masteredCueIds &&
            cue.id !in dismissedCueIds &&
            cue.id !in seenCueIds &&
            (lastHintAtMillis == 0L || now - lastHintAtMillis >= DAY_MILLIS)

    private companion object {
        const val DAY_MILLIS = 24 * 60 * 60 * 1_000L
    }
}

/**
 * Each DashboardAccount owns a private preference file. A second window can hold its own
 * store for the same account, so every write re-reads and merges under the same lock.
 * Manual help and version notes never clear the user's dismissals or demonstrated skills.
 */
internal class OnboardingStore(
    private val prefs: SharedPreferences,
    scopeKey: String,
) {
    private val storageKey = "onboarding_state_v1:$scopeKey"
    private val current = MutableStateFlow(load().snapshot())
    val state: StateFlow<OnboardingSnapshot> = current.asStateFlow()

    /** The caller retains the listener only while its window is attached. */
    fun observeChanges(): () -> Unit {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == storageKey) refresh()
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        refresh()
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    private fun refresh() = synchronized(writeLock) { current.value = load().snapshot() }

    fun setHintsEnabled(enabled: Boolean) {
        update { it.copy(hintsEnabled = enabled) }
    }

    fun tryShow(
        cue: GuidanceCue,
        now: Long,
    ): Boolean =
        update { previous ->
            if (previous.permits(cue, now)) {
                previous.copy(seenCueIds = previous.seenCueIds + cue.id, lastHintAtMillis = now)
            } else {
                previous
            }
        }

    fun dismiss(cue: GuidanceCue) {
        update { it.copy(dismissedCueIds = it.dismissedCueIds + cue.id) }
    }

    fun mastered(cue: GuidanceCue) {
        if (cue.id !in current.value.masteredCueIds) update { it.copy(masteredCueIds = it.masteredCueIds + cue.id) }
    }

    fun markWhatsNewSeen(versionCode: Int) {
        update { it.copy(lastSeenVersionCode = maxOf(it.lastSeenVersionCode, versionCode)) }
    }

    private fun update(transform: (OnboardingSnapshot) -> OnboardingSnapshot): Boolean =
        synchronized(writeLock) {
            val json = load()
            val previous = json.snapshot()
            val next = transform(previous)
            if (next != previous) {
                // Preserve unrelated account progress already recorded in this file across app upgrades.
                json
                    .put("hintsEnabled", next.hintsEnabled)
                    .put("seenCueIds", JSONArray(next.seenCueIds.sorted()))
                    .put("dismissedCueIds", JSONArray(next.dismissedCueIds.sorted()))
                    .put("masteredCueIds", JSONArray(next.masteredCueIds.sorted()))
                    .put("lastHintAtMillis", next.lastHintAtMillis)
                    .put("lastSeenVersionCode", next.lastSeenVersionCode)
                prefs.edit().putString(storageKey, json.toString()).apply()
            }
            current.value = next
            next != previous
        }

    private fun load(): JSONObject {
        val raw = prefs.getString(storageKey, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject().put("hintsEnabled", false) }
    }

    private fun JSONObject.snapshot() =
        OnboardingSnapshot(
            hintsEnabled = optBoolean("hintsEnabled", true),
            seenCueIds = ids("seenCueIds"),
            dismissedCueIds = ids("dismissedCueIds"),
            masteredCueIds = ids("masteredCueIds"),
            lastHintAtMillis = optLong("lastHintAtMillis", 0L).coerceAtLeast(0L),
            lastSeenVersionCode = optInt("lastSeenVersionCode", 0),
        )

    private fun JSONObject.ids(name: String): Set<String> =
        buildSet {
            val array = optJSONArray(name) ?: return@buildSet
            for (index in 0 until array.length()) {
                (array.opt(index) as? String)?.takeIf(String::isNotBlank)?.let(::add)
            }
        }

    private companion object {
        val writeLock = Any()
    }
}
