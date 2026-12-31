package app.hermes.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import java.util.UUID

internal object MobileReminderNotifications {
    private const val ACTION = "app.hermes.android.REVIEW_MOBILE_REMINDER"
    private const val SCHEME = "hermes-reminder-review"
    private const val PREFIX = "mobile:"
    private const val ID = 1
    private val posted = linkedSetOf<String>()

    fun intent(
        context: Context,
        id: String,
    ) = Intent(context, MobileReminderActivity::class.java)
        .setAction(ACTION)
        .setData(Uri.fromParts(SCHEME, id, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)

    fun reviewId(intent: Intent): String? {
        if (intent.action != ACTION) return null
        val uri = intent.data ?: return null
        val id = uri.schemeSpecificPart ?: return null
        return id.takeIf {
            runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) &&
                uri == Uri.fromParts(SCHEME, it, null)
        }
    }

    fun notification(
        context: Context,
        id: String,
    ): Notification {
        val review =
            PendingIntent.getActivity(
                context,
                0,
                intent(context, id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
            )
        return Notification
            .Builder(context, MOBILE_REMINDER_CHANNEL)
            .setSmallIcon(R.drawable.ic_comment)
            .setContentTitle("应用提醒已到时间")
            .setContentText("点按后在原账号中核对事项")
            .setContentIntent(review)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setTimeoutAfter(MOBILE_REMINDER_RETENTION)
            .setAutoCancel(true)
            .build()
    }

    private fun recipient(
        context: Context,
        account: DashboardAccount?,
        entry: MobileReminder,
    ): MobileReminderRecipient? {
        val profile = entry.profile ?: return null
        if (account == null || !account.signedInForReminders()) return null
        val owner = mobileReminderOwner(account, profile)
        if (owner != entry.owner) return null
        if (entry.phoneLogin != null && DashboardSessions.publishedPhoneReminderLogin()?.epoch != entry.phoneLogin) return null
        return MobileReminderRecipient(
            account,
            owner,
            account.api.nativeGateway.phoneProfileAccess(profile),
            MobileReminderRoster(context, account.storage.identity).permits(owner, entry.id),
        )
    }

    private fun notificationsAllowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            notificationAvailable(context, MOBILE_REMINDER_CHANNEL)

    fun renewalAccess(
        context: Context,
        entry: MobileReminder,
    ): MobileReminderAccess =
        MobileReminderAccess(entry, {
            recipient(context, DashboardSessions.publishedReminderAccount, entry)
        }, { notificationsAllowed(context) })

    /** Only the receiver may use a saved phone login. Boot and list reads still require the live account. */
    fun deliveryAccess(
        context: Context,
        dashboard: DashboardSessions,
        entry: MobileReminder,
        scheduled: () -> Boolean,
    ): MobileReminderAccess {
        val cold = dashboard.account == null
        return MobileReminderAccess(
            entry,
            current = {
                if (cold) dashboard.coldReminderRecipient(entry) else recipient(context, dashboard.account, entry)
            },
            notificationsAllowed = { notificationsAllowed(context) },
            scheduled = { (!cold && !entry.weekly) || scheduled() },
        )
    }

    @Synchronized
    fun submit(
        context: Context,
        entry: MobileReminder,
        access: MobileReminderAccess,
    ): MobileReminderOutcome {
        if (entry.profile == null) return MobileReminderOutcome.Unknown
        val manager = context.getSystemService(NotificationManager::class.java)
        val tag = PREFIX + entry.id
        return access.deliver(
            post = {
                manager.notify(tag, ID, notification(context, entry.id))
                posted.add(tag)
                if (posted.size > 64) posted.remove(posted.first())
            },
            retract = {
                manager.cancel(tag, ID)
                posted.remove(tag)
            },
        )
    }

    /** Serialize removal with the final account check. Leave pending alarms and local history intact. */
    @Synchronized
    fun hide(context: Context) {
        val manager =
            runCatching { context.getSystemService(NotificationManager::class.java) }.getOrNull()
                ?: return
        runCatching {
            for (notice in manager.activeNotifications) {
                val tag = notice.tag ?: continue
                if (notice.id == ID &&
                    tag.startsWith(PREFIX) &&
                    notice.notification.channelId == MOBILE_REMINDER_CHANNEL
                ) {
                    posted.add(tag)
                }
            }
        }
        for (tag in posted) runCatching { manager.cancel(tag, ID) }
        posted.clear()
    }
}

internal fun DashboardAccount.signedInForReminders() = api.hasSession() && api.reminderOwner(storage.key) == reminderOwner

internal suspend fun DashboardAccount.verifyReminderBot(profile: String): PhoneProfileAccess {
    check(signedInForReminders())
    val directory = api.nativeGateway.profileDirectory()
    val grant = api.nativeGateway.phoneProfileAccess(profile)
    check(profile in directory.profiles && signedInForReminders() && grant.current)
    return grant
}
