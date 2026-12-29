package app.hermes.android

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationCompat
import java.util.UUID

private const val GUIDE_NOTICE_CHANNEL = "screen_guide_controls"
private const val GUIDE_NOTICE_ID = 710282

internal enum class GuideNoticeStatus(
    val title: String,
) {
    Ready("已允许操作手机"),
    Watching("正在查看屏幕"),
    Operating("正在帮你操作"),
    Paused("手机操作已暂停"),
}

internal enum class GuideNoticeCommand { Pause, Resume, Stop }

/** Pause/resume belong to a displayed state. End belongs to exactly one live session. */
internal class GuideNoticeTickets {
    val stopId = UUID.randomUUID().toString()

    class Ticket(
        val status: GuideNoticeStatus,
        val pauseReason: GuidePauseReason? = null,
    ) {
        val id = UUID.randomUUID().toString()
        val primary = if (status == GuideNoticeStatus.Paused) GuideNoticeCommand.Resume else GuideNoticeCommand.Pause
    }

    private var current: Ticket? = null
    private var closed = false

    fun change(
        paused: Boolean,
        watching: Boolean,
        active: Boolean,
        pauseReason: GuidePauseReason? = null,
    ): Ticket? {
        if (closed) return null
        val status =
            when {
                paused -> GuideNoticeStatus.Paused
                !watching -> GuideNoticeStatus.Ready
                active -> GuideNoticeStatus.Operating
                else -> GuideNoticeStatus.Watching
            }
        val resolvedReason = if (status == GuideNoticeStatus.Paused) pauseReason else null
        if (status == current?.status && resolvedReason == current?.pauseReason) return null
        return Ticket(status, resolvedReason).also { current = it }
    }

    fun consume(
        id: String?,
        command: String?,
        canUsePrimary: () -> Boolean = { true },
    ): GuideNoticeCommand? {
        if (closed) return null
        if (command == GuideNoticeCommand.Stop.name && id == stopId) {
            close()
            return GuideNoticeCommand.Stop
        }
        val ticket = current ?: return null
        if (ticket.id != id || command != ticket.primary.name || !canUsePrimary()) return null
        current = null
        return ticket.primary
    }

    fun close() {
        current = null
        closed = true
    }
}

/** Only the live, user-started screen guide owns this receiver. No service or activity is started by a button. */
internal class GuideNotice(
    context: Context,
    private val pause: () -> Unit,
    private val resume: () -> Unit,
    private val stop: () -> Unit,
) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val action = app.packageName + ".GUIDE_CONTROL." + UUID.randomUUID()
    private val tickets = GuideNoticeTickets()
    private var primaryButton: PendingIntent? = null
    private var stopButton: PendingIntent? = null
    private var registered = false
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (owner !== this@GuideNotice || intent.action != action || !registered) return
                val command =
                    tickets.consume(intent.getStringExtra("ticket"), intent.getStringExtra("command")) {
                        notificationAvailable(app, GUIDE_NOTICE_CHANNEL)
                    } ?: return
                clearPrimary()
                when (command) {
                    GuideNoticeCommand.Pause -> pause()
                    GuideNoticeCommand.Resume -> resume()
                    GuideNoticeCommand.Stop -> stop()
                }
            }
        }

    @SuppressLint("MissingPermission")
    fun update(
        paused: Boolean,
        watching: Boolean,
        active: Boolean,
        pauseReason: GuidePauseReason? = null,
    ) {
        val ticket = tickets.change(paused, watching, active, pauseReason) ?: return
        if (owner !== this) {
            owner?.close()
            owner = this
        }
        val notifications = manager ?: return
        clearPrimary()
        try {
            if (!notificationAvailable(app, GUIDE_NOTICE_CHANNEL)) return hide()
            if (!registered) {
                notifications.createNotificationChannel(
                    NotificationChannel(GUIDE_NOTICE_CHANNEL, "手机操作", NotificationManager.IMPORTANCE_LOW).apply {
                        lockscreenVisibility = Notification.VISIBILITY_SECRET
                        setShowBadge(false)
                        enableLights(false)
                        enableVibration(false)
                        setSound(null, null)
                    },
                )
                app.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
                registered = true
            }
            val continuing = ticket.primary == GuideNoticeCommand.Resume
            val primary = control(ticket.id, ticket.primary).also { primaryButton = it }
            // Opening the shade can replace Watching with Ready while a finger is already on End.
            val end = stopButton ?: control(tickets.stopId, GuideNoticeCommand.Stop).also { stopButton = it }
            val notification =
                NotificationCompat
                    .Builder(app, GUIDE_NOTICE_CHANNEL)
                    .setSmallIcon(R.drawable.ic_phone_assist_page)
                    .setContentTitle(ticket.status.title)
                    .apply {
                        if (ticket.status == GuideNoticeStatus.Paused && ticket.pauseReason != null) {
                            setContentText(ticket.pauseReason.label)
                        }
                    }.setSilent(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setOngoing(true)
                    .setLocalOnly(true)
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                    .setAllowSystemGeneratedContextualActions(false)
                    .addAction(
                        if (continuing) R.drawable.ic_play else R.drawable.workspace_guide_pause,
                        if (continuing) "继续操作" else "暂停",
                        primary,
                    ).addAction(R.drawable.ic_stop, "结束", end)
                    .build()
            notifications.notify(GUIDE_NOTICE_CHANNEL, GUIDE_NOTICE_ID, notification)
        } catch (_: RuntimeException) {
            // System permission can change between checking and posting. The bubble remains in control.
            hide()
        }
    }

    private fun control(
        ticketId: String,
        command: GuideNoticeCommand,
    ): PendingIntent {
        val intent =
            Intent(action)
                .setPackage(app.packageName)
                .putExtra("ticket", ticketId)
                .putExtra("command", command.name)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT
        return PendingIntent.getBroadcast(app, command.ordinal, intent, flags)
    }

    private fun clearPrimary() {
        runCatching { primaryButton?.cancel() }
        primaryButton = null
    }

    private fun hide() {
        // A pending End can still be in flight when the user revokes notifications.
        clearPrimary()
        if (owner === this) runCatching { manager?.cancel(GUIDE_NOTICE_CHANNEL, GUIDE_NOTICE_ID) }
    }

    fun close() {
        tickets.close()
        hide()
        runCatching { stopButton?.cancel() }
        stopButton = null
        if (registered) {
            registered = false
            runCatching { app.unregisterReceiver(receiver) }
        }
        if (owner === this) owner = null
    }

    private companion object {
        var owner: GuideNotice? = null
    }
}

@Composable
internal fun GuideNoticeOption() {
    val context = LocalContext.current
    val resumed = rememberProfileResumeRevision()
    var revision by remember { mutableIntStateOf(0) }
    val request = rememberNotificationRequest(GUIDE_NOTICE_CHANNEL) { revision++ }
    val available = remember(context, resumed, revision) { notificationAvailable(context, GUIDE_NOTICE_CHANNEL) }
    if (!available) {
        ProfileSettingsRow("在通知栏暂停或结束", "开启", iconRes = R.drawable.ic_phone_assist_page, onClick = request)
    }
}
