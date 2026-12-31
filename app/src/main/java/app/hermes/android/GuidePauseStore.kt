package app.hermes.android

import java.util.UUID

/** A restored ready state needs matching private evidence. A failed preferences edit can change
 * the in-memory map, so neither a failed clear nor an old ready value alone permits execution. */
internal class GuidePauseStore(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Boolean,
    private val matches: (String, String) -> Boolean,
    private val grant: (String, String) -> Boolean,
    private val revoke: (String) -> Boolean,
) {
    private val pending = mutableMapOf<String, GuidePauseReason>()

    fun record(key: String) = GuidePauseRecord(this, key)

    @Synchronized
    fun restore(
        key: String,
        initialize: Boolean = true,
    ): GuidePauseReason? {
        pending[key]?.let { return it }
        return runCatching {
            val value = read(key)
            when {
                value == null -> if (!initialize || resume(key)) null else GuidePauseReason.Manual
                value.startsWith("ready:") && matches(key, value) -> null
                else -> GuidePauseReason.entries.firstOrNull { it.wireName == value } ?: GuidePauseReason.Manual
            }
        }.getOrDefault(GuidePauseReason.Manual)
    }

    @Synchronized
    fun pause(
        key: String,
        reason: GuidePauseReason,
    ): Boolean {
        pending[key] = reason
        val invalidated = runCatching { revoke(key) }.getOrDefault(false)
        val saved = runCatching { write(key, reason.wireName) }.getOrDefault(false)
        if (saved) pending.remove(key)
        if (!saved && !invalidated) runCatching { revoke(key) }.getOrDefault(false)
        return saved
    }

    @Synchronized
    fun resume(key: String): Boolean {
        val value = "ready:${UUID.randomUUID()}"
        if (!runCatching { write(key, value) && grant(key, value) }.getOrDefault(false)) {
            pending.putIfAbsent(key, GuidePauseReason.Manual)
            return false
        }
        pending.remove(key)
        return true
    }

    @Synchronized
    fun forget(key: String) {
        if (key !in pending && runCatching { read(key) == null }.getOrDefault(false)) return
        if (!runCatching { revoke(key) }.getOrDefault(false)) return
        if (runCatching { write(key, null) }.getOrDefault(false)) pending.remove(key)
    }

    @Synchronized
    fun preserve(
        old: MobileCapabilityGrant,
        replacement: MobileCapabilityGrant,
    ): Boolean {
        if (old.subject.normalizedOrigin != replacement.subject.normalizedOrigin ||
            old.subject.accountIdentity != replacement.subject.accountIdentity ||
            old.subject.botProfile != replacement.subject.botProfile ||
            old.copy(
                subject = replacement.subject,
                grantId = replacement.grantId,
                revocationGeneration = replacement.revocationGeneration,
                dataScope = old.dataScope.copy(allowSystemUiControl = false),
            ) != replacement
        ) {
            return false
        }
        val reason = restore(old.guidePauseKey(), initialize = false) ?: return true
        return pause(replacement.guidePauseKey(), reason)
    }
}

internal class GuidePauseRecord(
    private val store: GuidePauseStore,
    private val key: String,
) {
    fun restore() = store.restore(key)

    fun pause(reason: GuidePauseReason) = store.pause(key, reason)

    fun resume() = store.resume(key)

    fun forget() = store.forget(key)
}
