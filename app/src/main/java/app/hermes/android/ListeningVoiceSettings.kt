package app.hermes.android

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/**
 * One account feeds the Compose controls, foreground queue and the network write guard.
 * Only switchAccount can bind a different user. A late settings callback cannot switch accounts.
 */
internal object ListeningVoiceSettings {
    private var voices by mutableStateOf(AccountVoices())
    private var loggedOut = false
    private var loaded = false
    var activeAccountKey by mutableStateOf<String?>(null)
        private set
    var missingOfflineLocale by mutableStateOf<Locale?>(null)
        private set

    val engineModeState: ListeningTtsEngineMode get() = effective(null).engine
    val allowOnlineTtsState get() = engineModeState == ListeningTtsEngineMode.LOCAL_ONLINE_FALLBACK

    fun effective(profile: String?) = voices.effective(profile)

    fun overrides(profile: String?) = voices.overrides(profile)

    fun engineMode(
        context: Context,
        accountKey: String? = activeAccountKey,
    ): ListeningTtsEngineMode =
        if (accountKey == null || accountKey == activeAccountKey && loaded) engineModeState else switchAccount(context, accountKey)

    fun switchAccount(
        context: Context,
        accountKey: String?,
    ): ListeningTtsEngineMode {
        val target = accountKey?.trim()?.takeIf(String::isNotEmpty)
        if (activeAccountKey == target && loaded && !loggedOut) return engineModeState
        if (target == null || loggedOut || activeAccountKey != null && activeAccountKey != target) {
            resetToOfflineForAccountChange(context, target)
        } else {
            voices = AccountVoices.read(context.voicePreferences(target))
            activeAccountKey = target
            loaded = true
        }
        return engineModeState
    }

    fun release(
        context: Context,
        owner: String,
    ) {
        if (activeAccountKey == owner) resetToOfflineForAccountChange(context, null)
    }

    fun resetToOfflineForAccountChange(
        context: Context,
        accountKey: String?,
    ) {
        val previous = activeAccountKey
        val target = accountKey?.trim()?.takeIf(String::isNotEmpty)
        activeAccountKey = null
        voices = AccountVoices()
        loggedOut = target == null
        missingOfflineLocale = null
        ListeningQueue.pause()
        ListeningQueue.service?.finishPlayback()
        ListeningServerTtsBridge.clearForAccountSwitch(context.applicationContext.cacheDir)
        for (key in setOfNotNull(previous, target)) {
            val prefs = context.voicePreferences(key)
            val offline = AccountVoices.read(prefs).withdrawNetworkModes(prefs)
            if (key == target) voices = offline
        }
        activeAccountKey = target
        loaded = true
    }

    /** Apply one field to the latest state, preserving concurrent edits to the other fields. */
    fun update(
        context: Context,
        owner: String,
        profile: String?,
        transform: (VoiceOverrides) -> VoiceOverrides,
    ): Boolean {
        if (owner != activeAccountKey || !loaded || profile?.isBlank() == true) return false
        val previous = voices
        val choice = transform(previous.overrides(profile))
        if (!choice.valid) return false
        val next = previous.updated(profile, choice)
        if (next == previous) return true
        if (!next.save(context.voicePreferences(owner), profile)) return false
        publish(context, next)
        return true
    }

    /** A transfer must not bind another account or restore a network choice from a preview. */
    fun reloadPortable(
        context: Context,
        owner: String,
    ) {
        if (owner != activeAccountKey || !loaded) return
        val latest = PortableSpeech.read(context.voicePreferences(owner))
        publish(context, voices.copy(defaults = voices.defaults.copy(rate = latest.rate, skipCode = latest.skipCode)))
    }

    private fun publish(
        context: Context,
        next: AccountVoices,
    ) {
        val previous = voices
        val current = ListeningQueue.currentItem?.source?.profile
        val from = previous.effective(current)
        val to = next.effective(current)
        voices = next
        if (!from.samePlayback(to) || ListeningQueue.inBriefPlayback && from.autoRead != to.autoRead) {
            if (ListeningQueue.playing) ListeningQueue.pause()
            missingOfflineLocale = null
            if (from.engine == ListeningTtsEngineMode.SERVER_TTS && to.engine != from.engine) {
                cleanupServerTtsCache(context.applicationContext.cacheDir)
                ListeningQueue.clearMessage(onlyIfContains = "服务端")
            }
        }
        ListeningQueue.omitSkippedCode()
    }

    fun setEngineMode(
        context: Context,
        mode: ListeningTtsEngineMode,
        accountKey: String? = activeAccountKey,
    ): Boolean = accountKey != null && update(context, accountKey, null) { it.copy(engine = mode) }

    internal fun recordMissingOffline(locale: Locale) {
        missingOfflineLocale = locale
    }

    internal fun clearMissingOffline() {
        missingOfflineLocale = null
    }

    internal fun resetForTest(
        allowOnline: Boolean = false,
        mode: ListeningTtsEngineMode =
            if (allowOnline) ListeningTtsEngineMode.LOCAL_ONLINE_FALLBACK else ListeningTtsEngineMode.LOCAL_OFFLINE,
        accountKey: String? = null,
        loaded: Boolean = true,
    ) {
        activeAccountKey = accountKey
        loggedOut = false
        voices = AccountVoices(VoiceOverrides(engine = mode))
        missingOfflineLocale = null
        this.loaded = loaded
    }
}
