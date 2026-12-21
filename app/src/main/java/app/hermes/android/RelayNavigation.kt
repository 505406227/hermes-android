package app.hermes.android

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

/** A visible reader can postpone an alert. Presence alone never reads a
 * result, answers a question or tells another device that it was read. */
internal object RelayReading {
    private class Reader(
        val account: String,
        val profile: String,
        val sessions: Set<String>,
    )

    private val readers = mutableSetOf<Reader>()

    @Synchronized
    fun focus(
        account: String,
        profile: String,
        sessions: Set<String>,
    ): () -> Unit {
        val reader = Reader(account, profile, sessions)
        readers.add(reader)
        return { synchronized(this) { readers.remove(reader) } }
    }

    @Synchronized
    fun visible(
        entry: RelayRegistration,
        session: String,
    ): Boolean =
        readers.any {
            it.profile == entry.profile &&
                session in it.sessions &&
                relayScope(it.account, it.profile, entry.target.install) == entry.scope
        }
}

private class RelayTap(
    val entry: RelayRegistration,
    val item: RelayItem,
    val snapshot: UnreadSnapshot,
    val selected: DeliveryPermission,
)

@Composable
internal fun BindRelayNotifications(
    activity: MainActivity,
    account: DashboardAccount?,
    state: ChatState,
    openings: NoticeOpenings,
    directoryReady: Boolean,
    mayLeave: Boolean,
    allowed: (String, String) -> Boolean,
    capture: (String, String) -> UnreadSnapshot,
    open: (String, SessionInfo, UnreadSnapshot) -> Boolean,
) {
    if (account == null || account.api.phone != null) return
    val store = remember(activity) { PushRelayStore(activity) }
    val snapshot by rememberUpdatedState(capture)
    val present by rememberUpdatedState(open)
    val canRead by rememberUpdatedState(allowed)
    val canLeave by rememberUpdatedState(mayLeave)
    var pending by remember(account, openings) { mutableStateOf<RelayTap?>(null) }

    DisposableEffect(activity, account, openings) {
        val listener =
            Consumer<Intent> { intent ->
                val token = RelayNotifications.consume(intent) ?: return@Consumer
                if (!account.signedInForReminders() || DashboardSessions.get(activity).account !== account) return@Consumer
                for (entry in store.all()) {
                    if (!entry.belongsTo(account) || entry.stage != RelayStage.Active) continue
                    val item = store.take(entry, token) ?: continue
                    val before = snapshot(entry.profile, item.event.session)
                    pending = RelayTap(entry, item, before, openings.begin())
                    return@Consumer
                }
                state.hint = "这条提醒已处理或已失效"
            }
        val lifecycle =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME && account.signedInForReminders()) {
                    PushRelayCoordinator.refreshFlags(activity, account)
                }
            }
        activity.intent?.let(listener::accept)
        activity.addOnNewIntentListener(listener)
        activity.lifecycle.addObserver(lifecycle)
        onDispose {
            activity.lifecycle.removeObserver(lifecycle)
            activity.removeOnNewIntentListener(listener)
        }
    }

    LaunchedEffect(account) {
        val registration =
            store.all().firstOrNull {
                it.stage == RelayStage.Active && it.flags.any && it.firebase != null && it.belongsTo(account) && store.current(it)
            } ?: return@LaunchedEffect
        try {
            RelayFirebaseClient.register(activity, registration)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A missing Play service or unavailable project must not disable polling.
        }
    }

    val tap = pending?.takeIf { it.selected() }
    LaunchedEffect(tap, state.logged, directoryReady, mayLeave) {
        if (tap == null || !state.logged || !directoryReady || !mayLeave) return@LaunchedEffect
        val entry = tap.entry
        val item = tap.item
        val profile = entry.profile
        val generation = state.authGeneration
        val auth = account.api.nativeGateway.authenticationGeneration
        val grant = account.api.nativeGateway.phoneProfileAccess(profile)

        fun valid() =
            pending === tap &&
                tap.selected() &&
                canLeave &&
                state.logged &&
                generation == state.authGeneration &&
                auth == account.api.nativeGateway.authenticationGeneration &&
                grant.current &&
                store.visible(entry, item) &&
                account.permitsNotice(activity, profile) &&
                canRead(profile, item.event.session) &&
                relayFlags(activity, account).allows(item.event)

        val info =
            try {
                if (valid()) PushRelayCoordinator.reviewTap(activity, account, entry, item, ::valid) else null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        ensureActive()
        if (pending !== tap || !tap.selected()) return@LaunchedEffect
        val opened =
            info != null &&
                valid() &&
                AndroidPhoneLock(activity).unlocked() &&
                present(profile, info, tap.snapshot)
        pending = null
        if (!opened && account.signedInForReminders()) state.hint = "无法核实这条提醒，请在消息列表核对原会话"
    }
}
