package app.hermes.android

import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay

/** Only controls with a measurable failed attempt qualify for unsolicited help. */
internal enum class GuidanceCue(
    val id: String,
    @param:StringRes val messageRes: Int,
    val settleMillis: Long,
) {
    Unread("tip_unread_drag", R.string.parity_hint_unread, 1_300L),
    Activity("tip_right_drawer", R.string.parity_hint_activity, 1_800L),
}

internal enum class GuidanceStage { Quiet, Accent, Hint }

/** Pure clock-driven recognizer. Waiting alone, switching objects and cancelled gestures give no credit. */
internal class BlockedGesture {
    private var previous: Any? = null
    private var firstAt = 0L
    private var interveningTouches = 0

    fun touch() {
        if (++interveningTouches > 1) reset()
    }

    fun record(
        target: Any,
        elapsedMillis: Long,
    ): Boolean {
        val repeat =
            previous === target &&
                interveningTouches == 1 &&
                elapsedMillis - firstAt in 1L..12_000L
        reset()
        if (!repeat) {
            firstAt = elapsedMillis
            previous = target
        }
        return repeat
    }

    fun reset() {
        previous = null
        interveningTouches = 0
    }

    fun forget(target: Any) {
        if (previous === target) reset()
    }
}

/** Window-local, ephemeral. Only the concrete control can report an attempt or completion. */
internal class GuidanceHost(
    val store: OnboardingStore,
    val eligible: () -> Boolean,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val wallTime: () -> Long = System::currentTimeMillis,
) {
    private val attempts = BlockedGesture()
    var pending by mutableStateOf<GuidanceTarget?>(null)
        private set
    private var available = false

    fun setAvailable(value: Boolean) {
        available = value
        if (!value) interrupt()
    }

    fun touch() {
        pending?.let(::cancel)
        attempts.touch()
    }

    fun interrupt() {
        attempts.reset()
        pending?.let(::cancel)
    }

    fun cancel(target: GuidanceTarget) {
        attempts.forget(target)
        if (pending === target) {
            target.stage = GuidanceStage.Quiet
            pending = null
        }
    }

    fun missed(target: GuidanceTarget) {
        if (!available || !eligible() || !store.state.value.permits(target.cue, wallTime())) {
            interrupt()
            return
        }
        if (attempts.record(target, elapsed())) pending = target
    }

    suspend fun display(target: GuidanceTarget) {
        delay(target.cue.settleMillis)
        if (pending !== target || !available || !eligible() || !store.tryShow(target.cue, wallTime())) {
            cancel(target)
            return
        }
        target.stage = GuidanceStage.Accent
        delay(750)
        if (pending === target && available && eligible()) {
            target.stage = GuidanceStage.Hint
            delay(6_000)
        }
        cancel(target)
    }
}

internal class GuidanceTarget(
    private val host: GuidanceHost,
    val cue: GuidanceCue,
) {
    var stage by mutableStateOf(GuidanceStage.Quiet)

    fun missed() = host.missed(this)

    fun cancel() = host.cancel(this)

    fun mastered() {
        cancel()
        host.store.mastered(cue)
    }

    fun dismiss() {
        cancel()
        host.store.dismiss(cue)
    }
}

internal val LocalGuidance = staticCompositionLocalOf<GuidanceHost?> { null }

/** [identity] stays in the composition. It must change when the actual operation target changes. */
@Composable
internal fun rememberGuidanceTarget(
    cue: GuidanceCue,
    identity: Any,
): GuidanceTarget? {
    val host = LocalGuidance.current ?: return null
    val target = remember(host, cue, identity) { GuidanceTarget(host, cue) }
    DisposableEffect(target) { onDispose { target.cancel() } }
    return target
}

/** Observe without consuming the user's input. The first new touch cancels an already scheduled cue. */
internal fun Modifier.observeGuidance(host: GuidanceHost?): Modifier {
    if (host == null) return this
    return this
        .onPreviewKeyEvent {
            host.interrupt()
            false
        }.pointerInput(host) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                host.touch()
            }
        }
}

@Composable
private fun touchExplorationEnabled(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) } ?: return true
    var enabled by remember(manager) { mutableStateOf(manager.isTouchExplorationEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        manager.addTouchExplorationStateChangeListener(listener)
        enabled = manager.isTouchExplorationEnabled
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

/** One observer and at most one timer per active window, independent of the number of rows. */
@Composable
internal fun GuidanceDriver(host: GuidanceHost) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val window = LocalWindowInfo.current
    val density = LocalDensity.current
    val exploration = touchExplorationEnabled()
    val preferences by host.store.state.collectAsState()
    val eligible by remember(host) { derivedStateOf(host.eligible) }
    val pending = host.pending
    val current = pending?.cue?.id
    val available =
        preferences.hintsEnabled &&
            (current == null || current !in preferences.masteredCueIds && current !in preferences.dismissedCueIds) &&
            !exploration &&
            lifecycle.isAtLeast(Lifecycle.State.RESUMED) &&
            window.isWindowFocused &&
            WindowInsets.ime.getBottom(density) == 0 &&
            with(density) {
                window.containerSize.height >= 270.dp.roundToPx() &&
                    window.containerSize.width >= 240.dp.roundToPx() &&
                    fontScale <= 1.5f
            } &&
            eligible
    DisposableEffect(host) {
        val stop = host.store.observeChanges()
        onDispose {
            stop()
            host.setAvailable(false)
        }
    }
    SideEffect { host.setAvailable(available) }
    LaunchedEffect(host, pending, available) {
        if (available && pending != null) host.display(pending)
    }
}

@Composable
internal fun rememberRootGuidanceHost(
    workspaceHandle: WorkspaceSessionHandle,
    homeNav: RootHomeNavigationOwner,
    activeTarget: ActiveChatSessionTarget,
    hasPendingReview: () -> Boolean,
): GuidanceHost {
    val state = homeNav.state
    val profiles = workspaceHandle.profiles
    val wave2 = workspaceHandle.wave2
    val parity = homeNav.parity
    val navigation = homeNav.navigation
    val inboxState = homeNav.inboxState
    val session = activeTarget.session
    val currentRoom = activeTarget.room
    val showSessionHistory = activeTarget.showSessionHistory
    val guideRequests by parity.serverRequestRouter.pendingRequests.collectAsState()
    val guideEligible by rememberUpdatedState<() -> Boolean> {
        state.logged &&
            state.authGeneration == navigation.generation &&
            state.current === session &&
            profiles.directoryVerified &&
            showSessionHistory &&
            (navigation.workspace == null || navigation.atRoot) &&
            navigation.settingsOrigin?.selecting != true &&
            !hasPendingReview() &&
            inboxState.requestedPrompt == null &&
            state.hint == null &&
            guideRequests.isEmpty() &&
            !wave2.splitState.composerFocused &&
            parity.allowsGuidance() &&
            session.allowsGuidance()
    }
    return remember(
        parity,
        state.authGeneration,
        session,
        session.accessRevision,
        currentRoom?.key,
        navigation.page,
        navigation.tab,
    ) {
        val generation = state.authGeneration
        val access = session.accessRevision
        GuidanceHost(
            store = parity.onboardingStore,
            eligible = { generation == state.authGeneration && access == session.accessRevision && guideEligible() },
        )
    }
}

internal fun ParityRootState.allowsGuidance(): Boolean =
    activeRoute == null &&
        activeChatOverlay == null &&
        !directoryOpen &&
        !showFourTierStop &&
        review == null &&
        !commandPaletteController.visible &&
        errorRecoveryController.activeReport == null &&
        serverRequestRouter.pendingRequests.value.isEmpty()

internal fun SessionState.allowsGuidance(): Boolean =
    !running &&
        !groupSending &&
        !preparingPhonePrompt &&
        !directoryOpening &&
        !loadingMore &&
        !historyRetrying &&
        !awaitingEarlierReply &&
        !stale &&
        !previewUnavailable &&
        !showingPreview &&
        !hasComposerDraft &&
        !holdingQueue &&
        !desktopUnconfirmed &&
        pendingText.isEmpty() &&
        historyError == null &&
        approvalBusy == null &&
        observedNative == null &&
        nativePending == null &&
        pendingInquiry == null &&
        rewrite == null &&
        suggestion == null &&
        queueFeedback == null
