package app.hermes.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle

internal fun relayFlags(
    context: Context,
    account: DashboardAccount,
): RelayFlags {
    val inbox = ResultInboxStore.get(context, account.storage.key)
    return RelayFlags(
        inbox.state.value.notificationsEnabled && notificationAvailable(context, ResultReminders.CHANNEL),
        context.promptNoticesEnabled(account) && notificationAvailable(context, PROMPT_NOTICE_CHANNEL),
    )
}

internal object RelayNotifications {
    const val ID = 710283
    private const val OPEN = "app.hermes.android.OPEN_RELAY_ACTIVITY"

    private fun address(token: String) =
        Uri
            .Builder()
            .scheme("hermes-relay")
            .authority("open")
            .appendPath(token)
            .build()

    fun intent(
        context: Context,
        token: String,
    ): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(OPEN)
            .setData(address(token))
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun consume(intent: Intent): String? {
        if (intent.action != OPEN) return null
        val uri = intent.data
        intent.action = null
        intent.data = null
        val token = uri?.pathSegments?.singleOrNull() ?: return null
        return token.takeIf { relayId.matches(it) && uri == address(it) }
    }

    private fun handle(
        context: Context,
        token: String,
        flags: Int,
    ): PendingIntent? =
        PendingIntent.getActivity(
            context,
            0,
            intent(context, token),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE or flags,
        )

    fun notification(
        context: Context,
        token: String,
        prompt: Boolean,
        durationMillis: Long,
        quickReply: QuickReplyBinding? = null,
    ): Notification {
        val builder =
            Notification
                .Builder(context, if (prompt) PROMPT_NOTICE_CHANNEL else ResultReminders.CHANNEL)
                .setSmallIcon(R.drawable.ic_comment)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(if (prompt) "有新的私聊请求待处理" else "有新的任务结果")
                .setContentIntent(requireNotNull(handle(context, token, PendingIntent.FLAG_CANCEL_CURRENT)))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(durationMillis)
                .setAutoCancel(true)
        if (!prompt && quickReply != null) {
            // Request codes can collide across relay posts. Keep the reply and return intents tied to this publication.
            val publication = phoneTextDigest(token)
            val (action, _) = NotificationQuickReplySupport.buildQuickReplyActionWithNonce(context, quickReply, publication)
            builder.setExtras(Bundle().apply { putString(ResultReminders.RESULT_PUBLICATION, publication) })
            builder.addAction(action)
        }
        return builder.build()
    }

    private fun resolveQuickReplyBinding(
        context: Context,
        item: RelayItem,
        token: String,
    ): QuickReplyBinding? {
        if (!isEligibleRelayEventForQuickReply(item.event)) return null
        val appContext = context.applicationContext
        val account = DashboardSessions.get(appContext).account ?: return null
        if (!account.api.hasSession()) return null
        val store = PushRelayStore(appContext)
        val registration = store.latest(item.device) ?: return null
        return resolveRelayQuickReplyBinding(
            event = item.event,
            registration = registration,
            registrationCurrent = store.current(registration),
            registrationBelongsToAccount = registration.belongsTo(account),
            accountIdentity = account.storage.identity,
            origin = account.api.origin.toString(),
            profilePermitted = { profile -> account.permitsNotice(appContext, profile) },
            notificationTag = token,
            notificationId = ID,
        )
    }

    fun post(
        context: Context,
        item: RelayItem,
    ): Boolean {
        val token = item.token ?: return false
        val prompt = item.event.prompt
        val channel = if (prompt) PROMPT_NOTICE_CHANNEL else ResultReminders.CHANNEL
        val seconds = item.until - System.currentTimeMillis() / 1000L
        if (seconds !in 1..86400L || !notificationAvailable(context, channel)) return false
        val manager =
            runCatching {
                requireNotNull(context.getSystemService(NotificationManager::class.java)).apply {
                    createNotificationChannel(
                        NotificationChannel(
                            channel,
                            if (prompt) "私聊审批与追问" else "任务完成通知",
                            NotificationManager.IMPORTANCE_DEFAULT,
                        ).apply { lockscreenVisibility = Notification.VISIBILITY_SECRET },
                    )
                }
            }.getOrNull() ?: return false
        val quickReply = if (prompt) null else resolveQuickReplyBinding(context, item, token)
        val notification = notification(context, token, prompt, seconds * 1000L, quickReply)
        // An exception once we entered notify() may be a lost Binder reply.
        manager.notify(token, ID, notification)
        return true
    }

    fun updateQuickReplyIfCurrent(
        context: Context,
        account: DashboardAccount,
        authentication: Long,
        target: QuickReplyTarget,
        update: (stillCurrent: () -> Boolean) -> Unit,
    ) {
        val publication = target.resultPublication ?: return
        if (publication != phoneTextDigest(target.notificationTag)) return
        val store = PushRelayStore(context)
        val entry = store.enabled(account, target.profile) ?: return
        val inbox = ResultInboxStore.get(context, account.storage.key)
        // Match the lock order used by dismissEntryNotices and seeRelay. The inbox owns
        // listing permissions and the relay store owns the exact published token.
        synchronized(inbox) {
            store.updateQuickReplyIfCurrent(
                entry,
                target.notificationTag,
                target.sessionId,
                stillCurrent = {
                    inbox.state.value.notificationsEnabled &&
                        inbox.permitsRelay(account, entry.profile, target.sessionId) &&
                        notificationAvailable(context, ResultReminders.CHANNEL) &&
                        account.permitsNotice(context, entry.profile) &&
                        account.api.nativeGateway.authenticationGeneration == authentication &&
                        DashboardSessions.currentAccount() === account &&
                        !RelayReading.visible(entry, target.sessionId) &&
                        active(context, target.notificationTag, publication)
                },
                update = update,
            )
        }
    }

    fun active(
        context: Context,
        token: String,
        publication: String? = null,
    ): Boolean =
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any {
                it.id == ID &&
                    it.tag == token &&
                    (publication == null || ResultReminders.publicationOf(it.notification) == publication)
            } == true
        }.getOrDefault(false)

    fun cancel(
        context: Context,
        token: String,
    ) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(token, ID) }
        runCatching { handle(context, token, PendingIntent.FLAG_NO_CREATE)?.cancel() }
    }

    fun retain(
        context: Context,
        tokens: Set<String>,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val posted = runCatching { manager.activeNotifications }.getOrNull() ?: return
        for (entry in posted) {
            val token = entry.tag ?: continue
            if (entry.id == ID && token !in tokens) cancel(context, token)
        }
    }
}
