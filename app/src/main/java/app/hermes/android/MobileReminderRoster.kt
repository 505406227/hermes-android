package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import app.hermes.android.gateway.PhoneProtocol
import java.util.UUID
import java.util.concurrent.CancellationException

internal inline fun <T> withReminderStorageCheck(block: () -> T): T? =
    try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: RuntimeException) {
        null
    }

internal class ReminderCancellationNotSaved : IllegalStateException()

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
    private val cancelledKey = "unconfirmed_cancellations"
    private val indexedKey = "cancellations_indexed_v1"
    private val warningKey = "cancellation_not_saved"

    private fun saved(name: String = key): Set<String>? =
        withReminderStorageCheck {
            val raw: Set<*> = prefs.getStringSet(name, null) ?: return@withReminderStorageCheck null
            raw.mapTo(hashSetOf()) {
                val value = it as String
                if (name == cancelledKey && UUID.fromString(value).toString() != value) return@withReminderStorageCheck null
                value
            }
        }

    private fun orderedIds(ids: Set<String>) = ids.sorted().joinToString(",")

    /** A legacy account may never have needed a cancellation list. Once present, its independent
     * digest must agree even if Android loads a truncated XML file as an empty map. */
    fun cancelledIds(): Set<String>? =
        synchronized(prefs) {
            withReminderStorageCheck {
                val indexed = prefs.contains(indexedKey)
                val hasRecord = evidence?.hasRecord(cancelledKey) == true
                if (!prefs.contains(cancelledKey)) {
                    return@withReminderStorageCheck if (indexed || hasRecord || prefs.contains(warningKey)) null else emptySet()
                }
                val ids = saved(cancelledKey) ?: return@withReminderStorageCheck null
                if (ids.isEmpty() && prefs.contains(warningKey)) return@withReminderStorageCheck null
                if (evidence == null) return@withReminderStorageCheck ids
                if (hasRecord) {
                    if (!evidence.matches(cancelledKey, orderedIds(ids))) return@withReminderStorageCheck null
                } else if (indexed || !evidence.grant(cancelledKey, orderedIds(ids))) {
                    return@withReminderStorageCheck null
                }
                if (!indexed && !prefs.commitRevocation { putBoolean(indexedKey, true) }) {
                    markUnconfirmed()
                    if (ids.isEmpty()) return@withReminderStorageCheck null
                }
                ids
            }
        }

    fun needsCancellationReview(): Boolean =
        synchronized(prefs) {
            withReminderStorageCheck { prefs.contains(warningKey) || cancelledIds() == null } != false
        }

    fun observeCancellations(changed: () -> Unit): AutoCloseable {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, name ->
                if (name == null || name == cancelledKey || name == warningKey) changed()
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    private fun markUnconfirmed() {
        // commit(false) can already have changed the live map. Keep the warning until a verified repair.
        withReminderStorageCheck {
            prefs
                .edit()
                .putBoolean(warningKey, true)
                .putString("delivery-revision", Api.newIdempotencyKey())
                .commit()
        }
    }

    private fun saveCancellations(
        ids: Set<String>,
        refresh: Boolean = false,
    ): Boolean {
        // A stale but well-formed XML is just as dangerous as a missing one after a failed write.
        val protected = evidence?.grant(cancelledKey, orderedIds(ids)) != false
        val saved =
            prefs.commitRevocation {
                if (refresh) putString("delivery-revision", Api.newIdempotencyKey())
                if (evidence != null) putBoolean(indexedKey, true)
                if (ids.isEmpty() && evidence == null) remove(cancelledKey) else putStringSet(cancelledKey, ids)
                remove(warningKey)
            }
        return saved && protected
    }

    /** An explicit retry cannot infer an empty disk from an earlier failed in-memory deletion. */
    fun retryCancellationReview(
        scheduled: SharedPreferences,
        verify: () -> Unit,
    ): Boolean =
        synchronized(scheduled) {
            withReminderStorageCheck { confirmEmpty(scheduled, verify) } == true
        }

    fun confirmRemoval(
        removed: MobileReminder,
        scheduled: SharedPreferences,
    ) {
        check(Thread.holdsLock(scheduled))
        val profile = removed.profile ?: return
        if (removed.owner != mobileReminderOwner(account, profile)) return
        confirmEmpty(scheduled)
    }

    private fun confirmEmpty(
        scheduled: SharedPreferences,
        verify: (() -> Unit)? = null,
    ): Boolean =
        synchronized(prefs) {
            // A failed logout may have lost even the warning marker. Only automatic cleanup can skip the flush.
            if (verify == null && !needsCancellationReview()) return@synchronized true
            verify?.invoke()
            for ((id, raw) in scheduled.all) {
                if (id.length != 36) continue
                val item = MobileReminder.decode(id, raw as? String ?: return@synchronized false) ?: return@synchronized false
                if (item.owner == mobileReminderOwner(account, item.profile ?: return@synchronized false)) return@synchronized false
            }
            if (verify != null) {
                verify()
                if (!scheduled.commitRevocation { putString("delivery-revision", Api.newIdempotencyKey()) }) {
                    verify()
                    markUnconfirmed()
                    return@synchronized false
                }
                verify()
            }
            val saved = saveCancellations(emptySet(), refresh = verify != null) && cancelledIds()?.isEmpty() == true
            if (!saved) markUnconfirmed()
            saved
        }

    fun permits(
        owner: String,
        reminderId: String? = null,
    ): Boolean? =
        synchronized(prefs) {
            val cancelled = if (reminderId == null) emptySet() else cancelledIds()
            if (reminderId != null && reminderId in cancelled.orEmpty()) return@synchronized false
            val owners = saved() ?: return@synchronized null
            when {
                owner !in owners || evidence?.matches(owner, owner) == false -> false
                cancelled == null -> null
                else -> true
            }
        }

    /** Retire only this account's pending alarms. A failed disk commit can still mutate the in-memory preferences. */
    fun retire(
        exit: MobileProfileExit,
        scheduled: SharedPreferences,
        cancelPending: (String) -> Unit,
    ) {
        require(exit.owner == account)
        synchronized(scheduled) {
            val prior = cancelledIds()
            val previous = prior.orEmpty()
            val retired = mutableSetOf<String>()
            for ((id, raw) in scheduled.all) {
                if (id.length != 36) continue
                val entry = MobileReminder.decode(id, raw as? String ?: continue) ?: continue
                val profile = entry.profile ?: continue
                if (entry.owner != mobileReminderOwner(account, profile)) continue
                if (id in previous || exit.removesProfile(profile)) retired.add(id)
            }
            if (retired.isEmpty() && previous.isEmpty() && prior != null) return
            try {
                val removed =
                    scheduled.commitRevocation {
                        for (id in retired) remove(id)
                        if (retired.isEmpty()) putString("delivery-revision", Api.newIdempotencyKey())
                    }
                synchronized(prefs) {
                    if (!removed) {
                        // Only a durable denial can protect these IDs after a process restart.
                        if (prior == null || !saveCancellations(previous + retired)) {
                            markUnconfirmed()
                            throw ReminderCancellationNotSaved()
                        }
                    } else if (previous.isNotEmpty()) {
                        val remaining = previous.filterTo(mutableSetOf(), scheduled::contains)
                        if (remaining != previous && !saveCancellations(remaining)) markUnconfirmed()
                    }
                }
                check(removed)
            } finally {
                for (id in retired) withReminderStorageCheck { cancelPending(id) }
            }
        }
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

/** A boot receiver can run before login. Match explicit cancellations, never infer them from missing access. */
internal fun reminderCancellationCheck(
    active: String?,
    registered: () -> Collection<String>,
    load: (String) -> Set<String>?,
): (MobileReminder) -> Boolean? {
    val accounts by lazy(LazyThreadSafetyMode.NONE) { withReminderStorageCheck(registered).orEmpty() }
    val known = mutableMapOf<Pair<String, String>, Set<String>?>()
    return check@{ entry ->
        val profile = entry.profile ?: return@check false
        val key = entry.owner to profile
        if (key !in known) {
            fun matches(identity: String) = mobileReminderOwner(identity, profile) == entry.owner
            val account = active?.takeIf(::matches) ?: accounts.firstOrNull(::matches)
            known[key] = account?.let { withReminderStorageCheck { load(it) } }
        }
        known[key]?.contains(entry.id)
    }
}

/** A saved home identifies a cancellation list. It cannot authorize delivery or renew a plan. */
internal fun phoneReminderIdentity(home: String?): String? =
    home?.takeIf(PhoneProtocol.instance::matches)?.let {
        AccountStorageScope.forAccount(phoneOrigin, NativeAccountIdentity(it, "device")).identity
    }

private fun Context.registeredReminderAccounts(): List<String> {
    // This phone does not use the server index. Either source can be unreadable at boot.
    val phone =
        withReminderStorageCheck {
            phoneReminderIdentity(getSharedPreferences("phone_entry", Context.MODE_PRIVATE).getString("active", null))
        }
    val servers =
        withReminderStorageCheck {
            getSharedPreferences("mo_dashboard_local_spaces", Context.MODE_PRIVATE).all.keys.mapNotNull { key ->
                if (!key.startsWith("account-")) return@mapNotNull null
                try {
                    AccountStorageScope.registered(key).identity
                } catch (_: LocalDataMigrationException) {
                    null
                }
            }
        }.orEmpty()
    return if (phone == null) servers else servers + phone
}

internal fun Context.reminderCancellationCheck(): (MobileReminder) -> Boolean? =
    reminderCancellationCheck(
        active = DashboardSessions.publishedReminderAccount?.storage?.identity,
        registered = ::registeredReminderAccounts,
        load = { MobileReminderRoster(this, it).cancelledIds() },
    )
