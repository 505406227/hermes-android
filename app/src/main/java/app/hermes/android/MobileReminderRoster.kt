package app.hermes.android

import android.content.Context
import android.content.SharedPreferences

/** A notification is not permission to run a phone tool. Keep only the Bot owner digests
 * last confirmed by a complete directory lookup, even if the next process starts offline. */
internal class MobileReminderRoster(
    private val prefs: SharedPreferences,
    private val account: String,
) {
    constructor(
        context: Context,
        account: String,
    ) : this(context.accountPreferences("mobile_reminder_roster", account), account)

    private val key = "confirmed_v1"

    private fun saved(): Set<String>? = runCatching { prefs.getStringSet(key, null) }.getOrNull()

    fun permits(owner: String): Boolean? = synchronized(prefs) { saved()?.contains(owner) }

    /** A first read can only remove owners. Reappearance before the active lookup succeeds
     * must not lift a denial, including after the process has been killed. */
    fun record(
        profiles: Collection<String>,
        complete: Boolean,
    ) {
        val owners = profiles.mapTo(hashSetOf()) { mobileReminderOwner(account, it) }
        synchronized(prefs) {
            val before = saved()
            val after = if (complete) owners else before?.intersect(owners) ?: return
            if (before == after) return
            // A failed commit can still have changed the in-memory copy. Never restore older grants.
            if (!prefs.edit().putStringSet(key, after).commit()) prefs.edit().remove(key).commit()
        }
    }
}
