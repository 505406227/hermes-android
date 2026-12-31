package app.hermes.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import java.util.UUID

internal data class ResultReminderOwner(
    val storageKey: String,
    val origin: String,
    val userId: String,
) {
    override fun toString() = "ResultReminderOwner(redacted)"
}

internal fun Api.reminderOwner(storageKey: String): ResultReminderOwner? {
    val current = identity ?: return null
    if (!AccountStorageScope.forAccount(origin, current).owns(storageKey)) return null
    return ResultReminderOwner(storageKey, origin.toString(), current.userId)
}

/** Both identifiers are opaque. The system never receives a title, Bot, server, account name or message. */
internal data class ResultNotice(
    val tag: String,
    val key: String,
)

private fun ResultReminderOwner.noticePrefix(): String {
    val identity = JSONArray(listOf(storageKey, origin, userId)).toString()
    return "results/" + UUID.nameUUIDFromBytes(identity.toByteArray()) + "/"
}

internal fun TaskResult.noticeFor(owner: ResultReminderOwner): ResultNotice? {
    if (interrupted || !unread || (source.kind != ResultKind.Native && source.kind != ResultKind.Group)) return null
    val bot = source.profile?.takeIf(nativeProfileName::matches) ?: return null
    if (source.owner.isBlank() || source.task.isBlank()) return null
    val conversation = JSONArray(listOf(source.kind.name, bot, source.storedId)).toString()
    return ResultNotice(owner.noticePrefix() + UUID.nameUUIDFromBytes(conversation.toByteArray()), key)
}

/** Keep a single slot per conversation. Reading an older reply cannot dismiss its replacement. */
internal class ResultNoticeQueue {
    private val pending = linkedMapOf<String, ResultNotice>()
    private val posted = mutableMapOf<String, ResultNotice>()
    val hasPending get() = pending.isNotEmpty()

    fun offer(item: ResultNotice): Boolean {
        val first = pending.isEmpty()
        pending[item.tag] = item
        return first
    }

    fun drain(): List<ResultNotice> = pending.values.toList().also { pending.clear() }

    fun published(item: ResultNotice) {
        posted[item.tag] = item
    }

    fun remove(keys: Set<String>): List<String> {
        pending.values.removeAll { it.key in keys }
        val tags = posted.values.filter { it.key in keys }.map { it.tag }
        tags.forEach(posted::remove)
        return tags
    }

    fun clear(): List<String> {
        pending.clear()
        return posted.keys.toList().also { posted.clear() }
    }
}

internal object ResultReminders {
    private const val ID = 710281
    const val CHANNEL = "mo_task_results"
    private const val ACTION = "app.hermes.android.OPEN_TASK_RESULT"
    private const val RESULT_KEY = "hermes_result_key"
    const val RESULT_PUBLICATION = "hermes_result_publication"

    /** Older releases scheduled per-turn polling. No new job is created. */
    fun cancelLegacyJob(context: Context) {
        runCatching {
            val jobs = context.getSystemService(JobScheduler::class.java)
            if (jobs?.getPendingJob(ID) != null) jobs.cancel(ID)
        }
    }

    /** On process recreation, adopt only the active account's still-unread notifications. */
    fun restore(
        context: Context,
        owner: ResultReminderOwner,
        unread: List<TaskResult>,
        queue: ResultNoticeQueue,
        links: ResultNoticeLinks,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val active = runCatching { manager.activeNotifications }.getOrNull() ?: return
        for (notice in active) {
            if (notice.id != ID) continue
            val key = notice.notification.extras?.getString(RESULT_KEY)
            val candidate = unread.firstOrNull { it.key == key }?.noticeFor(owner)
            if (candidate == null || candidate.tag != notice.tag || !links.pending(candidate)) {
                runCatching { manager.cancel(notice.tag, ID) }
            } else {
                queue.published(candidate)
            }
        }
    }

    private fun address(link: ResultNoticeLink): Uri =
        Uri
            .Builder()
            .scheme("hermes-result")
            .authority("inbox")
            .appendPath(link.notice.tag)
            .appendPath(link.notice.key)
            .appendPath(link.token)
            .build()

    fun intent(
        context: Context,
        link: ResultNoticeLink,
    ): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(ACTION)
            .setData(address(link))
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun notification(
        context: Context,
        link: ResultNoticeLink,
        quickReply: QuickReplyBinding? = null,
    ): Notification = buildNotificationWithNonce(context, link, quickReply).first

    private fun buildNotificationWithNonce(
        context: Context,
        link: ResultNoticeLink,
        quickReply: QuickReplyBinding?,
    ): Pair<Notification, String?> {
        val open =
            PendingIntent.getActivity(
                context,
                0,
                intent(context, link),
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
            )
        val extras = Bundle().apply { putString(RESULT_KEY, link.notice.key) }
        val builder =
            Notification
                .Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_comment)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText("有新的任务结果")
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .setAutoCancel(true)
        var issuedNonce: String? = null
        if (quickReply != null) {
            // The same conversation can be posted again while an older reply is in flight.
            // Extras alone would let FLAG_UPDATE_CURRENT retarget the older PendingIntent.
            val publication = phoneTextDigest(link.token)
            extras.putString(RESULT_PUBLICATION, publication)
            val (action, nonce) = NotificationQuickReplySupport.buildQuickReplyActionWithNonce(context, quickReply, publication)
            builder.addAction(action)
            issuedNonce = nonce
        }
        return builder.setExtras(extras).build() to issuedNonce
    }

    private fun resolveQuickReplyBinding(
        context: Context,
        link: ResultNoticeLink,
    ): QuickReplyBinding? {
        val appContext = context.applicationContext
        val account = DashboardSessions.get(appContext).account ?: return null
        if (!account.api.hasSession()) return null
        val owner = account.reminderOwner ?: return null
        if (!link.notice.tag.startsWith(owner.noticePrefix())) return null
        val result =
            ResultInboxStore
                .get(appContext, account.storage.key)
                .state
                .value
                .entries
                .firstOrNull { it.key == link.notice.key }
                ?: return null
        return resolveTaskResultQuickReplyBinding(
            result = result,
            owner = owner,
            notice = link.notice,
            accountIdentity = account.storage.identity,
            origin = account.api.origin.toString(),
            profilePermitted = { profile -> account.permitsNotice(appContext, profile) },
            notificationId = ID,
        )
    }

    fun notify(
        context: Context,
        link: ResultNoticeLink,
    ): Boolean = runCatching { submit(context, link) { true } }.getOrDefault(false)

    fun submit(
        context: Context,
        link: ResultNoticeLink,
        beforeNotify: () -> Boolean,
    ): Boolean {
        if (!notificationAvailable(context, CHANNEL)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "任务完成通知", NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            },
        )
        val quickReply = resolveQuickReplyBinding(context, link)
        val (content, issuedNonce) = buildNotificationWithNonce(context, link, quickReply)
        if (!beforeNotify()) {
            issuedNonce?.let { NotificationQuickReplySupport.nonceStore(context).revoke(it) }
            return false
        }
        manager.notify(link.notice.tag, ID, content)
        return true
    }

    fun updateQuickReplyIfCurrent(
        context: Context,
        account: DashboardAccount?,
        authentication: Long?,
        target: QuickReplyTarget,
        update: (stillCurrent: () -> Boolean) -> Unit,
    ) {
        if (target.notificationId != ID && target.notificationId != RelayNotifications.ID) return update { true }
        if (account == null || authentication == null || target.resultPublication == null) return
        if (DashboardSessions.get(context).account !== account ||
            externalHandoffAccountHash(account.storage.identity) != target.accountKeyHash ||
            account.api.origin.toString() != target.origin
        ) {
            return
        }
        if (target.notificationId == RelayNotifications.ID) {
            return RelayNotifications.updateQuickReplyIfCurrent(context, account, authentication, target, update)
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val shown = manager.activeNotifications.firstOrNull { it.id == ID && it.tag == target.notificationTag } ?: return
        val key = shown.notification.extras?.getString(RESULT_KEY) ?: return
        if (publicationOf(shown.notification) != target.resultPublication) return
        val notice = ResultNotice(target.notificationTag, key)
        val inbox = ResultInboxStore.get(context, account.storage.key)
        inbox.updateQuickReplyIfCurrent(account, authentication, target, notice, update)
    }

    fun publicationOf(notification: Notification): String? = notification.extras?.getString(RESULT_PUBLICATION)

    fun active(
        context: Context,
        notice: ResultNotice,
        publication: String? = null,
    ): Boolean =
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any {
                it.id == ID &&
                    it.tag == notice.tag &&
                    it.notification.extras?.getString(RESULT_KEY) == notice.key &&
                    (publication == null || publicationOf(it.notification) == publication)
            } == true
        }.getOrDefault(false)

    fun cancel(
        context: Context,
        tags: Collection<String>,
    ) {
        if (tags.isEmpty()) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        tags.forEach { tag -> runCatching { manager.cancel(tag, ID) } }
    }

    fun take(
        intent: Intent?,
        owner: ResultReminderOwner?,
    ): ResultNoticeLink? {
        if (intent?.action != ACTION) return null
        val uri = intent.data
        intent.action = null
        intent.data = null
        intent.removeExtra("dashboard_origin")
        intent.removeExtra("dashboard_user")
        if (owner == null || uri?.scheme != "hermes-result" || uri.host != "inbox") return null
        val path = uri.pathSegments
        if (path.size != 3 || !path[0].startsWith(owner.noticePrefix())) return null
        for (key in listOf(path[0].removePrefix(owner.noticePrefix()), path[1], path[2])) {
            if (runCatching { UUID.fromString(key).toString() }.getOrNull() != key) return null
        }
        return ResultNoticeLink(ResultNotice(path[0], path[1]), path[2]).takeIf { address(it) == uri }
    }
}
