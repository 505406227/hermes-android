package app.hermes.android

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
            this.profile.isNotBlank() &&
            this.account.isNotBlank() &&
            session.length <= 256 &&
            session.none(Char::isISOControl)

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

/** A reported page is one authorized transcript, not a directory preview or a covered pane. */
internal class ReadingPage(
    private val session: SessionState,
) {
    private val profile = session.botProfile
    private val id = session.sessionId
    private val stored = session.storedSessionId
    private val access = session.accessRevision

    fun matches(
        current: SessionState,
        visible: Boolean,
    ): Boolean =
        visible &&
            current === session &&
            current.accessRevision == access &&
            !profile.isNullOrBlank() &&
            profile == current.botProfile &&
            !id.isNullOrBlank() &&
            id == current.sessionId &&
            stored == current.storedSessionId &&
            current.hostedRoomKey == null &&
            !current.placeholderSid &&
            !current.directoryLegacy &&
            !current.directoryViewOnly &&
            !current.stale &&
            !current.previewUnavailable &&
            !current.showingPreview &&
            current.forkPreview.isEmpty() &&
            !isExternalChannelSource(current.sourceChannel)
}

@Composable
internal fun ReadingPresence(
    activity: MainActivity,
    gateway: NativeGateway,
    account: String,
    store: ResultInboxStore,
    session: SessionState,
    visible: Boolean,
    permitted: () -> Boolean,
) {
    val profile = session.botProfile ?: return
    val sid = session.sessionId ?: return
    val stored = session.storedSessionId
    val page = remember(session, profile, sid, stored, session.accessRevision) { ReadingPage(session) }
    if (!page.matches(session, visible)) return
    val access = rememberUpdatedState(permitted)
    val lock = remember(activity) { AndroidPhoneLock(activity) }
    val auth = gateway.authenticationGeneration
    WhileReaderFocused(gateway, account, page, auth, store) {
        fun live() = page.matches(session, access.value()) && gateway.authenticationGeneration == auth && lock.unlocked()
        val reader = MobileReader(account, profile, sid)
        if (!live() || !reader.matches(account, profile)) return@WhileReaderFocused
        val endFocus = RelayReading.focus(account, profile, setOfNotNull(sid, stored))
        var current: NativeGatewaySocket? = null
        var locked = false
        val listener =
            runCatching {
                lock.observe {
                    locked = true
                    endFocus()
                    current?.withdrawReading(reader)
                }
            }.getOrElse {
                endFocus()
                return@WhileReaderFocused
            }
        try {
            var lastInput = -1L
            var lastAlert: Boolean? = null
            while (currentCoroutineContext().isActive && !locked && live()) {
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
                // Without any observed input, elapsedRealtime would expose device uptime as fictitious idle time.
                if (online != null &&
                    input > 0L &&
                    (lastInput != input || lastAlert != alerts) &&
                    !locked &&
                    live() &&
                    gateway.readingSocket(reader, auth) === online
                ) {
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
