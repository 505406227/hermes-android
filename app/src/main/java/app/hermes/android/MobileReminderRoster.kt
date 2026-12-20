package app.hermes.android

import android.content.Context
import android.content.SharedPreferences

/** A notification is not permission to run a phone tool. Keep only the Bot owner digests
 * last confirmed by a complete directory lookup, even if the next process starts offline. */
internal class MobileReminderRoster(
    private val prefs: SharedPreferences,
    private val account: String,
    private val evidence: DeliveryEvidence? = null,
) {
    constructor(
        context: Context,
        account: String,
    ) : this(
        context.accountPreferences("mobile_reminder_roster", account),
        account,
        DeliveryEvidence(context, account, "reminder-owners"),
    )

    private val key = "confirmed_v1"

    private fun saved(): Set<String>? = runCatching { prefs.getStringSet(key, null) }.getOrNull()

    fun permits(owner: String): Boolean? =
        synchronized(prefs) {
            val owners = saved() ?: return@synchronized null
            owner in owners && evidence?.matches(owner, owner) != false
        }

    /** A first read can only remove owners. Reappearance before the active lookup succeeds
     * must not lift a denial, including after the process has been killed. */
    fun record(
        profiles: Collection<String>,
        complete: Boolean,
    ): Boolean {
        val owners = profiles.mapTo(hashSetOf()) { mobileReminderOwner(account, it) }
        synchronized(prefs) {
            val before = saved()
            val after = if (complete) owners else before?.intersect(owners) ?: return true
            for (expired in before.orEmpty() - after) evidence?.revoke(expired)
            if (before != after && !prefs.commitRevocation { putStringSet(key, after) }) {
                // If the ownership file cannot be saved, do not grant anything on this read.
                // With no second record even the previous grants cannot be trusted.
                if (evidence == null) prefs.commitRevocation { remove(key) }
                return false
            }
            if (!complete || evidence == null) return true
            var protected = true
            for (owner in after) if (!evidence.grant(owner, owner)) protected = false
            return protected
        }
    }
}
