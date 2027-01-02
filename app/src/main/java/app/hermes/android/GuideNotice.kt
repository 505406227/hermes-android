package app.hermes.android

import android.annotation.SuppressLint
import android.app.LocaleManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.os.LocaleList
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationCompat
import java.util.Locale
import java.util.UUID

private const val GUIDE_NOTICE_CHANNEL = "screen_guide_controls"
private const val GUIDE_NOTICE_ID = 710282

internal fun resolveTakeoverLocale(context: Context): HermesLocale {
    val manager = context.getSystemService(LocaleManager::class.java)
    val appLocales = manager?.applicationLocales?.toNonEmptyLocales().orEmpty()
    val managerSystem = manager?.systemLocales?.toNonEmptyLocales().orEmpty()
    val systemLocales =
        if (managerSystem.isNotEmpty()) {
            managerSystem
        } else {
            val resourcesLocales =
                Resources
                    .getSystem()
                    .configuration
                    .locales
                    .toNonEmptyLocales()
            resourcesLocales.ifEmpty { listOf(Locale.getDefault()) }
        }
    val selected =
        appLocales
            .firstOrNull()
            ?.toLanguageTag()
            ?.let(::resolveHermesLocale)
            ?: HermesLocale.SYSTEM
    return resolveEffectiveLocale(selected, systemLocales)
}

private fun LocaleList.toNonEmptyLocales(): List<Locale> =
    buildList {
        for (i in 0 until size()) {
            val locale = this@toNonEmptyLocales[i] ?: continue
            val tag = locale.toLanguageTag().trim()
            if (tag.isNotEmpty() && tag != "und") add(locale)
        }
    }

internal enum class GuideNoticeStatus(
    @param:StringRes val titleResId: Int,
) {
    Ready(R.string.parity_guide_notice_ready),
    Watching(R.string.parity_guide_notice_watching),
    Operating(R.string.parity_guide_notice_operating),
    Paused(R.string.parity_phone_control_paused_title),
    ;

    fun localizedTitle(
        context: Context,
        locale: HermesLocale,
    ): String = context.forHermesLocale(locale).resources.getString(titleResId)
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
    val isClosed: Boolean
        get() = closed

    fun change(
        paused: Boolean,
        watching: Boolean,
        active: Boolean,
        pauseReason: GuidePauseReason? = null,
        forceRefresh: Boolean = false,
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
        if (!forceRefresh && status == current?.status && resolvedReason == current?.pauseReason) return null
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

    fun clearCurrent() {
        current = null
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
    private val resolveLocale: () -> HermesLocale = { resolveTakeoverLocale(context) },
    private val canNotify: () -> Boolean = { notificationAvailable(context.applicationContext, GUIDE_NOTICE_CHANNEL) },
    private val publishNotification: ((GuideNoticeTickets.Ticket, HermesLocale) -> Unit)? = null,
    private val cancelNotification: (() -> Unit)? = null,
) {
    private val app = context.applicationContext
    private val manager =
        if (publishNotification == null) {
            app.getSystemService(NotificationManager::class.java)
        } else {
            null
        }
    private val action = app.packageName + ".GUIDE_CONTROL." + UUID.randomUUID()
    private val tickets = GuideNoticeTickets()
    private var primaryButton: PendingIntent? = null
    private var stopButton: PendingIntent? = null

    private data class NoticeState(
        val paused: Boolean,
        val watching: Boolean,
        val active: Boolean,
        val pauseReason: GuidePauseReason?,
    )

    private var controlRegistered = false
    private var localeRegistered = false
    private var lastChannelName: String? = null
    private var lastRenderedLocale: HermesLocale? = null
    private var lastState: NoticeState? = null
    private val localeReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (owner === this@GuideNotice && localeRegistered && intent.action == Intent.ACTION_LOCALE_CHANGED) {
                    refreshLocale()
                }
            }
        }
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (owner !== this@GuideNotice || intent.action != action || !controlRegistered) return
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

    fun refreshLocale() {
        if (owner !== this || (!controlRegistered && !localeRegistered && lastRenderedLocale == null)) return
        val snapshot = lastState ?: return
        update(snapshot.paused, snapshot.watching, snapshot.active, snapshot.pauseReason)
    }

    fun update(
        paused: Boolean,
        watching: Boolean,
        active: Boolean,
        pauseReason: GuidePauseReason? = null,
    ) {
        if (tickets.isClosed) return
        lastState = NoticeState(paused, watching, active, pauseReason)
        if (owner !== this) {
            owner?.close()
            owner = this
        }
        val publisher = publishNotification
        val notifications = manager
        if (publisher == null && notifications == null) return hide()
        try {
            if (!canNotify()) return hide()
            val locale = resolveLocale()
            val localeChanged = lastRenderedLocale != null && lastRenderedLocale != locale
            val ticket = tickets.change(paused, watching, active, pauseReason, forceRefresh = localeChanged) ?: return
            clearPrimary()
            if (publisher != null) {
                publisher(ticket, locale)
            } else {
                postSystemNotification(requireNotNull(notifications), ticket, locale)
            }
            lastRenderedLocale = locale
        } catch (_: RuntimeException) {
            // System permission can change between checking and posting. The bubble remains in control.
            hide()
        }
    }

    @SuppressLint("MissingPermission")
    private fun postSystemNotification(
        notifications: NotificationManager,
        ticket: GuideNoticeTickets.Ticket,
        locale: HermesLocale,
    ) {
        val localized = app.forHermesLocale(locale).resources
        val channelName = localized.getString(R.string.parity_guide_notice_channel_name)
        if (!controlRegistered || lastChannelName != channelName) {
            notifications.createNotificationChannel(
                NotificationChannel(GUIDE_NOTICE_CHANNEL, channelName, NotificationManager.IMPORTANCE_LOW).apply {
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                    setShowBadge(false)
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                },
            )
            lastChannelName = channelName
        }
        if (!controlRegistered) {
            app.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
            controlRegistered = true
        }
        if (!localeRegistered) {
            app.registerReceiver(localeReceiver, IntentFilter(Intent.ACTION_LOCALE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
            localeRegistered = true
        }
        val continuing = ticket.primary == GuideNoticeCommand.Resume
        val primary = control(ticket.id, ticket.primary).also { primaryButton = it }
        // Opening the shade can replace Watching with Ready while a finger is already on End.
        val end = stopButton ?: control(tickets.stopId, GuideNoticeCommand.Stop).also { stopButton = it }
        val pauseReasonText =
            ticket.pauseReason
                ?.takeIf { ticket.status == GuideNoticeStatus.Paused }
                ?.let { localized.getString(it.labelResId) }
        val notification =
            NotificationCompat
                .Builder(app, GUIDE_NOTICE_CHANNEL)
                .setSmallIcon(R.drawable.ic_phone_assist_page)
                .setContentTitle(localized.getString(ticket.status.titleResId))
                .apply {
                    if (pauseReasonText != null) {
                        setContentText(pauseReasonText)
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
                    localized.getString(
                        if (continuing) R.string.parity_phone_control_resume else R.string.parity_phone_control_pause,
                    ),
                    primary,
                ).addAction(R.drawable.ic_stop, localized.getString(R.string.parity_guide_notice_end), end)
                .build()
        notifications.notify(GUIDE_NOTICE_CHANNEL, GUIDE_NOTICE_ID, notification)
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
        tickets.clearCurrent()
        lastRenderedLocale = null
        if (owner === this) {
            val cancel = cancelNotification
            if (cancel != null) {
                runCatching { cancel() }
            } else {
                runCatching { manager?.cancel(GUIDE_NOTICE_CHANNEL, GUIDE_NOTICE_ID) }
            }
        }
    }

    fun close() {
        tickets.close()
        hide()
        runCatching { stopButton?.cancel() }
        stopButton = null
        lastChannelName = null
        lastRenderedLocale = null
        lastState = null
        if (controlRegistered) {
            controlRegistered = false
            runCatching { app.unregisterReceiver(receiver) }
        }
        if (localeRegistered) {
            localeRegistered = false
            runCatching { app.unregisterReceiver(localeReceiver) }
        }
        if (owner === this) owner = null
    }

    companion object {
        @Volatile
        private var owner: GuideNotice? = null

        fun refreshActiveLocale() {
            owner?.refreshLocale()
        }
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
        ProfileSettingsRow(
            stringResource(R.string.parity_guide_notice_option_title),
            stringResource(R.string.parity_guide_notice_option_enable),
            iconRes = R.drawable.ic_phone_assist_page,
            onClick = request,
        )
    }
}
