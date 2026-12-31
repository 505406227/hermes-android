package app.hermes.android

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The background receiver can start without an Activity. Only the live registry can create a route. */
internal class MobileHandoffNotifications(
    private val app: Context,
    private val sessions: DashboardSessions,
) {
    private val registry = MobileConnectorBackgroundRegistry
    private val system = PromptNotifications(app, handoff = true)
    private val queue = MobileHandoffNoticeQueue<Watch>(system::publish, system::release, system::clearOrphans)
    private val events = MutableStateFlow(0L)
    private val viewers = mutableSetOf<Any>()
    private var watch: Watch? = null

    private fun changed() = events.update { it + 1 }

    fun observe() {
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            system.clearOrphans()
            combine(
                snapshotFlow { sessions.account },
                registry.foregroundHandoffRevision,
                registry.activeRuntimeSubject,
                MobileRegistration.revision,
                events,
            ) { _, _, _, _, _ -> Unit }.collect { refresh() }
        }
    }

    fun visible(
        viewer: Any,
        started: Boolean,
    ) {
        if (started) viewers.add(viewer) else viewers.remove(viewer)
        changed()
    }

    /** Keep listeners only for the single active handoff. A stop or lock also cancels a tap waiting for the directory. */
    private inner class Watch(
        val account: DashboardAccount,
        val binding: ConnectorBackgroundBinding,
    ) : AutoCloseable {
        val access = account.api.nativeGateway.phoneProfileAccess(binding.subject.botProfile)
        var screenOff = false
            private set
        private val revoke = access.onRevoked(::changed)
        private val prefs = app.promptNoticePrefs(account)
        private val preference =
            SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                if (!app.promptNoticesEnabled(account)) queue.clear()
                changed()
            }
        private val detach = account.attachView { queue.clear() }
        private val grants = binding.store.addListener { changed() }
        private val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    when (intent.action) {
                        Intent.ACTION_SCREEN_OFF -> {
                            screenOff = true
                            queue.clear()
                        }
                        Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> screenOff = false
                    }
                    changed()
                }
            }

        init {
            prefs.registerOnSharedPreferenceChangeListener(preference)
            app.registerReceiver(
                receiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                    addAction(Intent.ACTION_TIME_CHANGED)
                    addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                    addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                },
                Context.RECEIVER_NOT_EXPORTED,
            )
        }

        override fun close() {
            revoke.dispose()
            prefs.unregisterOnSharedPreferenceChangeListener(preference)
            detach()
            grants.close()
            app.unregisterReceiver(receiver)
        }
    }

    private class Pending(
        val revision: Long,
        val epoch: Long,
        val summary: ForegroundHandoffSummary,
    )

    private fun pending(binding: ConnectorBackgroundBinding): Pending? =
        runCatching {
            val revision = registry.foregroundHandoffRevision.value
            if (revision == 0L) return null
            val epoch = binding.sessionEpochProvider()
            val summary = registry.foregroundHandoffSummary(binding.subject, epoch, binding.coordinator) ?: return null
            Pending(revision, epoch, summary)
        }.getOrNull()

    private fun refresh() {
        val account = sessions.account
        val binding = registry.currentBinding()
        val snapshot = if (account != null && binding != null) pending(binding) else null
        val previous = watch
        if (snapshot == null ||
            previous?.account !== account ||
            previous?.binding !== binding ||
            previous?.access?.current != true
        ) {
            queue.clear()
            previous?.close()
            watch = null
            if (snapshot == null || account == null || binding == null) return
            if (!account.api.nativeGateway
                    .phoneProfileAccess(binding.subject.botProfile)
                    .current
            ) {
                return
            }
            watch = Watch(account, binding)
        }
        queue.refresh(current(snapshot), viewers.isEmpty(), System.currentTimeMillis())
    }

    private fun current(snapshot: Pending? = null): MobileHandoffNotice<Watch>? =
        runCatching {
            val owner = watch ?: return null
            val account = owner.account
            val binding = owner.binding
            val subject = binding.subject
            val profile = subject.botProfile
            val gateway = account.api.nativeGateway
            val authentication = gateway.authenticationGeneration
            if (sessions.account !== account ||
                registry.currentBinding() !== binding ||
                !owner.access.current ||
                owner.screenOff ||
                !app.promptNoticesEnabled(account) ||
                !binding.current ||
                binding.deviceId != subject.deviceId ||
                !binding.phoneLock.unlocked() ||
                !account.permitsNotice(app, profile) ||
                resolveActiveMobileGrantSubject(app, account.api, account, profile)?.matches(subject) != true ||
                !notificationAvailable(app, PROMPT_NOTICE_CHANNEL)
            ) {
                return null
            }
            val state = snapshot ?: pending(binding) ?: return null
            if (state.revision != registry.foregroundHandoffRevision.value ||
                authentication != gateway.authenticationGeneration ||
                state.epoch != binding.sessionEpochProvider() ||
                registry.currentBinding() !== binding ||
                !owner.access.current
            ) {
                return null
            }
            MobileHandoffNotice(owner, authentication, state.epoch, state.revision, state.summary.count, state.summary.nextExpiryWallMs)
        }.getOrNull()

    fun consume(
        intent: Intent,
        account: DashboardAccount,
        onSelected: (MobileGrantSubject, Long, () -> Boolean) -> Unit,
    ): Boolean {
        val handle = system.consume(intent) ?: return false
        val target = queue.take(handle, current(), System.currentTimeMillis()) ?: return false
        if (target.owner.account !== account) return false
        onSelected(target.owner.binding.subject, target.epoch) {
            queue.stillSelected(target, current(), System.currentTimeMillis())
        }
        return true
    }
}

/** Opening a notification only selects a verified destination. It never takes a request from the connector. */
@Composable
internal fun BindMobileHandoffNotifications(
    activity: MainActivity,
    account: DashboardAccount?,
    state: ChatState,
    openings: NoticeOpenings,
    ready: () -> Boolean,
    onOpen: (MobileGrantSubject, Long) -> Unit,
) {
    if (account == null) return
    val scope = rememberCoroutineScope()
    val directoryReady by rememberUpdatedState(ready)
    val open by rememberUpdatedState(onOpen)
    val generation = state.authGeneration
    DisposableEffect(activity, account, state, generation, openings) {
        val notices = DashboardSessions.get(activity).handoffNotifications
        val viewer = Any()
        var opening: Job? = null
        val lifecycle = activity.lifecycle
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) opening?.cancel()
                notices.visible(viewer, lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            }
        val listener =
            Consumer<Intent> { intent ->
                notices.consume(intent, account) { subject, epoch, current ->
                    val selected = openings.begin()
                    opening?.cancel()
                    opening =
                        scope.launch {
                            val readyToOpen =
                                withTimeoutOrNull(5_000L) {
                                    combine(lifecycle.currentStateFlow, snapshotFlow { directoryReady() }) { status, verified ->
                                        status.isAtLeast(Lifecycle.State.RESUMED) && verified
                                    }.first { it }
                                } == true
                            // The resumed private chat can already have taken this request while we waited.
                            if (!selected() ||
                                !state.logged ||
                                state.authGeneration != generation ||
                                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                                !current()
                            ) {
                                return@launch
                            }
                            if (!readyToOpen || !directoryReady()) {
                                state.hint = "仍在核对会话，请稍后查看"
                                return@launch
                            }
                            open(subject, epoch)
                        }
                }
            }

        fun stop() {
            opening?.cancel()
            lifecycle.removeObserver(observer)
            notices.visible(viewer, false)
            activity.removeOnNewIntentListener(listener)
        }
        val detach = account.attachView(::stop)
        lifecycle.addObserver(observer)
        activity.intent?.let(listener::accept)
        activity.addOnNewIntentListener(listener)
        onDispose {
            detach()
            stop()
        }
    }
}
