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
    val firstLaunchSetupStatus: FirstLaunchSetupStatus = FirstLaunchSetupStatus.LEGACY_EXEMPT,
    val firstLaunchSkippedGroupIds: Set<String> = emptySet(),
    val firstLaunchSetupCompletedAtMillis: Long = 0L,
    val firstLaunchSetupVersion: Int = 0,
) {
    val shouldShowFirstLaunchSetup: Boolean
        get() = firstLaunchSetupStatus.shouldPresentAutomatically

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
    private val existingInstallWithoutRecord: Boolean = false,
) {
    private val storageKey = "onboarding_state_v1:$scopeKey"
    private val current =
        MutableStateFlow(
            load()?.snapshot()
                ?: OnboardingSnapshot(
                    hintsEnabled = false,
                    firstLaunchSetupStatus = FirstLaunchSetupStatus.LEGACY_EXEMPT,
                ),
        )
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

    private fun refresh() =
        synchronized(writeLock) {
            current.value =
                load()?.snapshot()
                    ?: current.value.copy(
                        hintsEnabled = false,
                        firstLaunchSetupStatus = FirstLaunchSetupStatus.LEGACY_EXEMPT,
                    )
        }

    fun setHintsEnabled(enabled: Boolean) {
        update(replaceUnreadable = true) { it.copy(hintsEnabled = enabled) }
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

    fun setFirstLaunchGroupSkipped(
        groupId: String,
        skipped: Boolean,
    ): Boolean {
        val cleanId = groupId.trim()
        if (cleanId.isEmpty()) return false
        return update(replaceUnreadable = false, mutateMemoryWhenUnreadable = false) { previous ->
            val updated =
                if (skipped) {
                    previous.firstLaunchSkippedGroupIds + cleanId
                } else {
                    previous.firstLaunchSkippedGroupIds - cleanId
                }
            previous.copy(firstLaunchSkippedGroupIds = updated)
        }
    }

    fun markFirstLaunchSetupCompleted(
        skippedGroupIds: Set<String> = current.value.firstLaunchSkippedGroupIds,
        nowMillis: Long = System.currentTimeMillis(),
        version: Int = FIRST_LAUNCH_SETUP_SCHEMA_VERSION,
    ) {
        update(replaceUnreadable = true) { previous ->
            previous.copy(
                firstLaunchSetupStatus = FirstLaunchSetupStatus.COMPLETED,
                firstLaunchSkippedGroupIds = skippedGroupIds.filterTo(linkedSetOf(), String::isNotBlank),
                firstLaunchSetupCompletedAtMillis = nowMillis.coerceAtLeast(0L),
                firstLaunchSetupVersion = version,
            )
        }
    }

    fun markFirstLaunchSetupSkipped(
        skippedGroupIds: Set<String> = current.value.firstLaunchSkippedGroupIds,
        nowMillis: Long = System.currentTimeMillis(),
        version: Int = FIRST_LAUNCH_SETUP_SCHEMA_VERSION,
    ) {
        update(replaceUnreadable = true) { previous ->
            previous.copy(
                firstLaunchSetupStatus = FirstLaunchSetupStatus.SKIPPED,
                firstLaunchSkippedGroupIds = skippedGroupIds.filterTo(linkedSetOf(), String::isNotBlank),
                firstLaunchSetupCompletedAtMillis = nowMillis.coerceAtLeast(0L),
                firstLaunchSetupVersion = version,
            )
        }
    }

    private fun update(
        replaceUnreadable: Boolean = false,
        mutateMemoryWhenUnreadable: Boolean = true,
        transform: (OnboardingSnapshot) -> OnboardingSnapshot,
    ): Boolean =
        synchronized(writeLock) {
            val loaded = load()
            val previous =
                loaded?.snapshot()
                    ?: current.value.copy(
                        hintsEnabled = false,
                        firstLaunchSetupStatus = FirstLaunchSetupStatus.LEGACY_EXEMPT,
                    )
            val next = transform(previous)
            // Only explicit user choices may replace an unreadable record.
            val canPersist = loaded != null || replaceUnreadable
            if (next != previous && !canPersist && !mutateMemoryWhenUnreadable) {
                current.value = previous
                return false
            }
            if (next != previous && canPersist) {
                val record = loaded?.json ?: JSONObject()
                val recordExisted = loaded?.existed == true
                if (!record.has("hintsEnabled") || previous.hintsEnabled != next.hintsEnabled) {
                    record.put("hintsEnabled", next.hintsEnabled)
                }
                if (!record.has("seenCueIds") || previous.seenCueIds != next.seenCueIds) {
                    record.put("seenCueIds", JSONArray(next.seenCueIds.sorted()))
                }
                if (!record.has("dismissedCueIds") || previous.dismissedCueIds != next.dismissedCueIds) {
                    record.put("dismissedCueIds", JSONArray(next.dismissedCueIds.sorted()))
                }
                if (!record.has("masteredCueIds") || previous.masteredCueIds != next.masteredCueIds) {
                    record.put("masteredCueIds", JSONArray(next.masteredCueIds.sorted()))
                }
                if (!record.has("lastHintAtMillis") || previous.lastHintAtMillis != next.lastHintAtMillis) {
                    record.put("lastHintAtMillis", next.lastHintAtMillis)
                }
                if (!record.has("lastSeenVersionCode") || previous.lastSeenVersionCode != next.lastSeenVersionCode) {
                    record.put("lastSeenVersionCode", next.lastSeenVersionCode)
                }
                if (previous.firstLaunchSetupStatus != next.firstLaunchSetupStatus) {
                    record.put("firstLaunchSetupStatus", next.firstLaunchSetupStatus.wire)
                }
                if (previous.firstLaunchSkippedGroupIds != next.firstLaunchSkippedGroupIds) {
                    record.put("firstLaunchSkippedGroupIds", JSONArray(next.firstLaunchSkippedGroupIds.sorted()))
                }
                if (previous.firstLaunchSetupCompletedAtMillis != next.firstLaunchSetupCompletedAtMillis) {
                    record.put("firstLaunchSetupCompletedAtMillis", next.firstLaunchSetupCompletedAtMillis)
                }
                if (previous.firstLaunchSetupVersion != next.firstLaunchSetupVersion) {
                    record.put("firstLaunchSetupVersion", next.firstLaunchSetupVersion)
                }
                prefs.edit().putString(storageKey, record.toString()).apply()
            }
            current.value = next
            next != previous
        }

    private fun load(): LoadedOnboardingRecord? =
        try {
            val raw = prefs.getString(storageKey, null)
            if (raw == null) {
                LoadedOnboardingRecord(JSONObject(), existed = false)
            } else {
                LoadedOnboardingRecord(JSONObject(raw), existed = true)
            }
        } catch (_: ClassCastException) {
            null
        } catch (_: org.json.JSONException) {
            null
        }

    private fun LoadedOnboardingRecord.snapshot(): OnboardingSnapshot {
        val rawSetupStatus = json.opt("firstLaunchSetupStatus") as? String
        return OnboardingSnapshot(
            hintsEnabled = !json.has("hintsEnabled") || json.opt("hintsEnabled") == true,
            seenCueIds = json.ids("seenCueIds"),
            dismissedCueIds = json.ids("dismissedCueIds"),
            masteredCueIds = json.ids("masteredCueIds"),
            lastHintAtMillis = json.optLong("lastHintAtMillis", 0L).coerceAtLeast(0L),
            lastSeenVersionCode = json.optInt("lastSeenVersionCode", 0),
            firstLaunchSetupStatus =
                FirstLaunchSetupStatus.fromStored(
                    raw = rawSetupStatus,
                    recordExisted = existed,
                    existingInstallWithoutRecord = existingInstallWithoutRecord,
                ),
            firstLaunchSkippedGroupIds = json.ids("firstLaunchSkippedGroupIds"),
            firstLaunchSetupCompletedAtMillis = json.optLong("firstLaunchSetupCompletedAtMillis", 0L).coerceAtLeast(0L),
            firstLaunchSetupVersion = json.optInt("firstLaunchSetupVersion", 0),
        )
    }

    private fun JSONObject.ids(name: String): Set<String> =
        buildSet {
            val array = optJSONArray(name) ?: return@buildSet
            for (index in 0 until array.length()) {
                (array.opt(index) as? String)?.takeIf(String::isNotBlank)?.let(::add)
            }
        }

    private class LoadedOnboardingRecord(
        val json: JSONObject,
        val existed: Boolean,
    )

    private companion object {
        val writeLock = Any()
    }
}
