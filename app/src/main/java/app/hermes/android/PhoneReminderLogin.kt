package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

internal const val PHONE_REMINDER_LOGIN = "reminder_login"

/** Keep an invalid selection untouched for repair. A setup choice is never a saved login. */
internal class SavedPhoneEntry(
    val home: String? = null,
    val mode: Boolean? = null,
    val login: PhoneReminderLogin? = null,
)

internal fun SharedPreferences.savedPhoneEntry(): SavedPhoneEntry =
    withReminderStorageCheck {
        val values = all
        if ("setup_local" in values) return@withReminderStorageCheck SavedPhoneEntry(mode = values["setup_local"] as? Boolean)
        val home = values["active"] as? String ?: return@withReminderStorageCheck null
        val identity = phoneReminderIdentity(home) ?: return@withReminderStorageCheck null
        val epoch = values[PHONE_REMINDER_LOGIN] as? String
        val login =
            if (epoch != null && runCatching { UUID.fromString(epoch).toString() == epoch }.getOrDefault(false)) {
                PhoneReminderLogin(home, identity, epoch)
            } else {
                null
            }
        SavedPhoneEntry(home, login = login)
    } ?: SavedPhoneEntry()

/** Continuity of one verified local login, only for alarms it already scheduled. No API or service access. */
internal class PhoneReminderLogin(
    val home: String,
    val identity: String,
    val epoch: String = UUID.randomUUID().toString(),
) {
    @Volatile private var ended = false

    fun owns(
        owner: String,
        profile: String,
    ): Boolean = !ended && owner == mobileReminderOwner(identity, profile)

    private fun evidence(context: Context) = DeliveryEvidence(context, identity, "phone-reminder-login")

    /** Issued only after the service and directory answered. Without durable evidence only live checks can pass. */
    fun issue(context: Context) {
        withReminderStorageCheck { evidence(context).grant(epoch, identity) }
    }

    fun confirmed(
        context: Context,
        prefs: SharedPreferences,
    ): Boolean =
        !ended &&
            prefs.savedPhoneEntry().login?.let { it.home == home && it.epoch == epoch } == true &&
            withReminderStorageCheck { evidence(context).matches(epoch, identity) } == true &&
            !ended

    fun recipient(
        context: Context,
        prefs: SharedPreferences,
        entry: MobileReminder,
    ): MobileReminderRecipient? {
        val profile = entry.profile ?: return null
        if (entry.phoneLogin != epoch || !owns(entry.owner, profile) || !confirmed(context, prefs)) return null
        val grant = MobileProfileSessions.capture(phoneOrigin.toString(), identity, profile)
        val roster = MobileReminderRoster(context, identity)
        val permitted = roster.permits(entry.owner, entry.id)
        val confirmed = if (permitted == true && roster.needsCancellationReview()) null else permitted
        return MobileReminderRecipient(this, entry.owner, grant, confirmed).takeUnless { ended }
    }

    /** Invalidate in memory first. A delayed XML write must not revive the dismissed login. */
    fun end(
        context: Context,
        prefs: SharedPreferences? = null,
    ) {
        ended = true
        if (withReminderStorageCheck { evidence(context).revoke(epoch) } != true &&
            prefs?.savedPhoneEntry()?.login?.epoch == epoch
        ) {
            prefs.commitRevocation { remove(PHONE_REMINDER_LOGIN) }
        }
    }
}
