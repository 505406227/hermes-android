package app.hermes.android

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject

/** A foreground reading lease never acknowledges a result or answers an approval. */
internal class MobileReader(
    val account: String,
    val profile: String,
    val session: String,
) {
    fun matches(
        account: String?,
        profile: String,
    ): Boolean =
        this.account == account &&
            this.profile == profile &&
            session.isNotBlank() &&
            session.length <= 256

    fun report(
        now: Long,
        inputAt: Long,
        alerts: Boolean,
    ): JSONObject =
        JSONObject()
            .put("sessions", JSONArray().put(session))
            .put("basis", "page")
            .put("idle_seconds", (now - inputAt.coerceIn(0, now)).toDouble() / 1000)
            .put("can_alert", alerts)

    companion object {
        // Empty without can_alert is a withdrawal on both generations of the protocol.
        fun away(): JSONObject =
            JSONObject()
                .put("sessions", JSONArray())
                .put("basis", "page")
                .put("idle_seconds", 0)
                .put("away", true)
    }
}

@Composable
internal fun ReadingPresence(
    activity: MainActivity,
    gateway: NativeGateway,
    account: String,
    store: ResultInboxStore,
    session: SessionState,
    visible: Boolean,
) {
    val profile = session.botProfile ?: return
    val sid = session.sessionId?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return
    if (!visible ||
        session.hostedRoomKey != null ||
        session.placeholderSid ||
        session.directoryLegacy ||
        session.previewUnavailable ||
        isExternalChannelSource(session.sourceChannel)
    ) {
        return
    }
    val lock = remember(activity) { AndroidPhoneLock(activity) }
    WhileReaderFocused(gateway, account, session, profile, sid, session.accessRevision) {
        val reader = MobileReader(account, profile, sid)
        val endFocus = RelayReading.focus(account, profile, setOfNotNull(sid, session.storedSessionId))
        val auth = gateway.authenticationGeneration
        var current: NativeGatewaySocket? = null
        var locked = false
        val listener =
            lock.observe {
                locked = true
                endFocus()
                current?.withdrawReading(reader)
            }
        try {
            var lastInput = -1L
            var lastAlert: Boolean? = null
            while (currentCoroutineContext().isActive &&
                !locked &&
                lock.unlocked() &&
                session.botProfile == profile &&
                session.sessionId == sid &&
                !session.previewUnavailable &&
                gateway.authenticationGeneration == auth
            ) {
                val online = gateway.readingSocket(reader, auth)
                val input = activity.lastInteractionAt
                val alerts =
                    store.state.value.notificationsEnabled &&
                        runCatching {
                            notificationAvailable(activity, ResultReminders.CHANNEL)
                        }.getOrDefault(false)
                if (current !== online) {
                    current?.withdrawReading(reader)
                    current = online
                    lastAlert = null
                }
                if (online != null && (lastInput != input || lastAlert != alerts)) {
                    if (online.showReading(reader, SystemClock.elapsedRealtime(), input, alerts)) {
                        lastInput = input
                        lastAlert = alerts
                    }
                }
                // This only samples local state. Neither a timer nor idle reading count as user input.
                delay(2500)
            }
        } finally {
            endFocus()
            current?.withdrawReading(reader)
            listener.close()
        }
    }
}
