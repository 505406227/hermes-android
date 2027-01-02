package app.hermes.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** One explicit grant. A tool call borrows the foreground window; idle time never reads the screen. */
internal fun foregroundReadAttempts(wait: Boolean): Int = if (wait) 10 else 3

internal fun foregroundReadStepDelayMs(wait: Boolean): Long = if (wait) 110L else 60L

internal fun mergeForegroundRejection(
    previous: ScreenReadRejection,
    current: ScreenReadRejection,
): ScreenReadRejection =
    if (previous == ScreenReadRejection.Restricted || current == ScreenReadRejection.Restricted) {
        ScreenReadRejection.Restricted
    } else {
        ScreenReadRejection.Unavailable
    }

internal fun resolveScreenReadRejectionCode(reason: ScreenReadRejection): String =
    when (reason) {
        ScreenReadRejection.Restricted -> "not_allowed"
        ScreenReadRejection.Unavailable -> "no_window"
    }

internal fun resolveSecondaryReadRejectionCode(reason: ScreenReadRejection): String =
    when (reason) {
        ScreenReadRejection.Restricted -> "not_allowed"
        ScreenReadRejection.Unavailable -> "stale_element"
    }

internal sealed interface NextScrollDecision {
    data class Continue(
        val target: PhoneElement,
    ) : NextScrollDecision

    data object ReachedEdge : NextScrollDecision

    data object Stale : NextScrollDecision

    data object Restricted : NextScrollDecision
}

internal fun decideNextScrollStep(
    initialFrame: PhoneFrame,
    initialTarget: PhoneElement,
    step: PhoneStep,
    refreshedFrame: PhoneFrame?,
    live: Boolean,
    permitted: Boolean,
): NextScrollDecision {
    if (!live || !permitted) return NextScrollDecision.Restricted
    if (refreshedFrame == null || !refreshedFrame.sameWindow(initialFrame)) return NextScrollDecision.Stale
    val idx = locateTargetElementIndex(initialTarget, refreshedFrame.elements) ?: return NextScrollDecision.Stale
    val matched = refreshedFrame.elements[idx]
    if (matched.role != initialTarget.role) return NextScrollDecision.Stale
    val initialBox = initialTarget.box()
    val matchedBox = matched.box()
    if (initialBox == null || matchedBox == null || guideBoxIoU(initialBox, matchedBox) < MIN_ELEMENT_IOU) {
        return NextScrollDecision.Stale
    }
    if (step !in matched.steps) {
        val opposite = oppositeScrollStep(step)
        return if (opposite != null && opposite in matched.steps) {
            NextScrollDecision.ReachedEdge
        } else {
            NextScrollDecision.Stale
        }
    }
    return NextScrollDecision.Continue(matched)
}

internal fun rankDefaultScrollTargets(
    elements: List<PhoneElement>,
    step: PhoneStep,
): List<PhoneElement> {
    val candidates = elements.filter { step in it.steps }
    if (candidates.size <= 1) return candidates
    val isVertical = step == PhoneStep.Forward || step == PhoneStep.Backward

    fun span(element: PhoneElement): Long {
        val box = element.box() ?: return 0L
        return (if (isVertical) box.height else box.width).coerceAtLeast(0).toLong()
    }
    val maxSpan = candidates.maxOf(::span)
    if (maxSpan <= 0L) return candidates
    val substantial = ArrayList<PhoneElement>(candidates.size)
    val smaller = ArrayList<PhoneElement>(candidates.size)
    for (candidate in candidates) {
        if (span(candidate) * 100L >= maxSpan * 35L) {
            substantial.add(candidate)
        } else {
            smaller.add(candidate)
        }
    }
    return substantial + smaller
}

internal fun confirmedScrollResult(
    acceptedResult: () -> JSONObject,
    stepsExecuted: Int,
): JSONObject =
    acceptedResult()
        .put("effect", "confirmed")
        .put("verified", true)
        .put("steps_executed", stepsExecuted)

internal fun suspectedNoopScrollResult(
    stepsExecuted: Int,
    message: String = "Scroll input was sent, but no visible movement was observed.",
): JSONObject =
    JSONObject()
        .put("ok", true)
        .put("message", message)
        .put("effect", "suspected_noop")
        .put("verified", false)
        .put("steps_executed", stepsExecuted)
        .put("no_progress_observed", true)

internal fun unverifiableScrollProgressResult(
    stepsExecuted: Int,
    message: String = "Scroll input was sent, but axis-aligned movement was not observed.",
): JSONObject =
    JSONObject()
        .put("ok", true)
        .put("message", message)
        .put("effect", "unverifiable")
        .put("verified", false)
        .put("steps_executed", stepsExecuted)

internal fun unverifiableScrollAfterInput(
    stepsExecuted: Int,
    message: String = "Scroll input was sent, but the foreground view changed before completion.",
    code: String = "scroll_outcome_unverifiable",
): JSONObject =
    computerFailure(code, message)
        .put("effect", "unverifiable")
        .put("verified", false)
        .put("steps_executed", stepsExecuted)

internal fun annotatePartialScrollError(
    res: JSONObject,
    stepsExecuted: Int,
): JSONObject {
    if (stepsExecuted <= 0) return res
    if (res.optString("code") == "stale_element") {
        return unverifiableScrollAfterInput(stepsExecuted).put("input_submitted", true)
    }
    val out =
        res
            .put("steps_executed", stepsExecuted)
            .put("input_submitted", true)
    if (out.optString("code") == "gesture_not_dispatched") {
        val message =
            "Earlier scroll input was dispatched to Android, and a subsequent gesture was not accepted; " +
                "the overall outcome is unknown."
        out
            .put("code", "timeout_outcome_unknown")
            .put("input_code", "timeout_outcome_unknown")
            .put("message", message)
            .put("tree_markdown", "timeout_outcome_unknown: $message")
            .put("effect", "unverifiable")
            .put("verified", false)
    } else if (out.optString("code") != "timeout_outcome_unknown" && !out.has("effect")) {
        out.put("effect", "unverifiable").put("verified", false)
    }
    return out
}

internal suspend fun executeAxScroll(
    initialFrame: PhoneFrame,
    initialTarget: PhoneElement,
    step: PhoneStep,
    amount: Int,
    isPaused: () -> Boolean,
    isLive: () -> Boolean,
    isPermitted: () -> Boolean,
    readFrame: () -> PhoneFrame?,
    submitStep: suspend (PhoneFrame, PhoneElement) -> JSONObject,
    settle: suspend () -> Unit,
    pausedError: () -> JSONObject,
    restrictedError: () -> JSONObject,
    acceptedResult: () -> JSONObject,
    nowUptimeMs: () -> Long = { 0L },
    readScrollEvents: (Long) -> List<ScrollEventFact> = { emptyList() },
): JSONObject {
    var executed = 0
    var prevFrame = initialFrame
    var prevBox = initialTarget.box()
    var lastTarget = initialTarget
    var stepStartMs = 0L

    fun withExecuted(res: JSONObject): JSONObject = annotatePartialScrollError(res, executed)

    for (i in 0 until amount) {
        val stepFrame: PhoneFrame
        val stepTarget: PhoneElement
        if (i == 0) {
            if (isPaused()) return withExecuted(pausedError())
            if (!isLive() || !isPermitted()) return withExecuted(if (isPaused()) pausedError() else restrictedError())
            stepFrame = initialFrame
            stepTarget = initialTarget
        } else {
            settle()
            if (isPaused()) return withExecuted(pausedError())
            if (!isLive() || !isPermitted()) return withExecuted(if (isPaused()) pausedError() else restrictedError())
            val refreshed = readFrame()
            if (isPaused()) return withExecuted(pausedError())
            val permitted = isPermitted()
            when (val next = decideNextScrollStep(initialFrame, initialTarget, step, refreshed, isLive(), permitted)) {
                is NextScrollDecision.Continue -> {
                    val curFrame = requireNotNull(refreshed)
                    val curBox = next.target.box() ?: prevBox
                    when (
                        evaluateScrollProgress(
                            prevFrame,
                            curFrame,
                            step,
                            prevBox,
                            curBox,
                            readScrollEvents(stepStartMs),
                        )
                    ) {
                        ScrollProgressVerdict.Confirmed -> Unit
                        ScrollProgressVerdict.NoProgress -> return suspectedNoopScrollResult(executed)
                        ScrollProgressVerdict.Unverifiable -> return unverifiableScrollProgressResult(executed)
                    }
                    prevFrame = curFrame
                    prevBox = curBox
                    stepFrame = curFrame
                    stepTarget = next.target
                }
                NextScrollDecision.ReachedEdge -> {
                    val curFrame = requireNotNull(refreshed)
                    val nextBox =
                        locateTargetElementIndex(lastTarget, curFrame.elements)
                            ?.let { curFrame.elements[it].box() }
                            ?: prevBox
                    return when (
                        evaluateScrollProgress(
                            prevFrame,
                            curFrame,
                            step,
                            prevBox,
                            nextBox,
                            readScrollEvents(stepStartMs),
                        )
                    ) {
                        ScrollProgressVerdict.Confirmed ->
                            confirmedScrollResult(acceptedResult, executed).put("reached_edge", true)
                        ScrollProgressVerdict.NoProgress ->
                            suspectedNoopScrollResult(executed).put("reached_edge", true)
                        ScrollProgressVerdict.Unverifiable ->
                            unverifiableScrollProgressResult(executed).put("reached_edge", true)
                    }
                }
                NextScrollDecision.Stale -> {
                    return if (isPaused()) withExecuted(pausedError()) else unverifiableScrollAfterInput(executed)
                }
                NextScrollDecision.Restricted -> return withExecuted(if (isPaused()) pausedError() else restrictedError())
            }
        }
        stepStartMs = nowUptimeMs()
        val res = submitStep(stepFrame, stepTarget)
        if (res.optBoolean("isError", false)) return withExecuted(res)
        executed++
        lastTarget = stepTarget
    }
    settle()
    if (isPaused()) return withExecuted(pausedError())
    if (!isLive() || !isPermitted()) return withExecuted(if (isPaused()) pausedError() else restrictedError())
    val finalRefreshed = readFrame()
    if (isPaused()) return withExecuted(pausedError())
    if (!isLive() || !isPermitted()) return withExecuted(if (isPaused()) pausedError() else restrictedError())
    if (finalRefreshed == null || !finalRefreshed.sameWindow(initialFrame)) {
        return unverifiableScrollAfterInput(executed)
    }
    return when (
        val next =
            decideNextScrollStep(initialFrame, initialTarget, step, finalRefreshed, live = true, permitted = true)
    ) {
        is NextScrollDecision.Continue -> {
            val nextBox = next.target.box() ?: prevBox
            when (
                evaluateScrollProgress(
                    prevFrame,
                    finalRefreshed,
                    step,
                    prevBox,
                    nextBox,
                    readScrollEvents(stepStartMs),
                )
            ) {
                ScrollProgressVerdict.Confirmed -> confirmedScrollResult(acceptedResult, executed)
                ScrollProgressVerdict.NoProgress -> suspectedNoopScrollResult(executed)
                ScrollProgressVerdict.Unverifiable -> unverifiableScrollProgressResult(executed)
            }
        }
        NextScrollDecision.ReachedEdge -> {
            val nextBox =
                locateTargetElementIndex(lastTarget, finalRefreshed.elements)
                    ?.let { finalRefreshed.elements[it].box() }
                    ?: prevBox
            when (
                evaluateScrollProgress(
                    prevFrame,
                    finalRefreshed,
                    step,
                    prevBox,
                    nextBox,
                    readScrollEvents(stepStartMs),
                )
            ) {
                ScrollProgressVerdict.Confirmed ->
                    confirmedScrollResult(acceptedResult, executed).put("reached_edge", true)
                ScrollProgressVerdict.NoProgress ->
                    suspectedNoopScrollResult(executed).put("reached_edge", true)
                ScrollProgressVerdict.Unverifiable ->
                    unverifiableScrollProgressResult(executed).put("reached_edge", true)
            }
        }
        NextScrollDecision.Stale -> unverifiableScrollAfterInput(executed)
        NextScrollDecision.Restricted -> withExecuted(restrictedError())
    }
}

internal fun oppositeScrollStep(step: PhoneStep): PhoneStep? =
    when (step) {
        PhoneStep.Forward -> PhoneStep.Backward
        PhoneStep.Backward -> PhoneStep.Forward
        PhoneStep.ScrollLeft -> PhoneStep.ScrollRight
        PhoneStep.ScrollRight -> PhoneStep.ScrollLeft
        else -> null
    }

internal enum class NoAxScrollFallback {
    ReachedEdge,
    NoTarget,
    SwipeGesture,
}

internal fun decideNoAxScrollFallback(
    frame: PhoneFrame,
    step: PhoneStep,
    homePackages: Set<String>,
): NoAxScrollFallback {
    if (frame.truncated) {
        return NoAxScrollFallback.NoTarget
    }
    if (frame.packageName in homePackages) {
        return NoAxScrollFallback.NoTarget
    }
    val opposite = oppositeScrollStep(step)
    if (opposite != null && frame.elements.any { it.role == PhoneRole.Scroll && opposite in it.steps }) {
        return NoAxScrollFallback.ReachedEdge
    }
    if (frame.elements.any { it.role == PhoneRole.Scroll }) {
        return NoAxScrollFallback.NoTarget
    }
    return NoAxScrollFallback.SwipeGesture
}

internal suspend fun executeFallbackSwipeScroll(
    initialFrame: PhoneFrame,
    step: PhoneStep,
    repetitions: Int,
    viewportBox: GuideVisualBox? = null,
    clampedFrom: Int? = null,
    isPaused: () -> Boolean,
    isLive: () -> Boolean,
    isPermitted: () -> Boolean,
    checkSafety: () -> Boolean,
    readFrame: () -> PhoneFrame?,
    dispatchSwipe: suspend () -> Boolean,
    settle: suspend () -> Unit,
    pausedError: () -> JSONObject,
    restrictedError: () -> JSONObject,
    unknownError: () -> JSONObject,
    acceptedResult: () -> JSONObject,
    nowUptimeMs: () -> Long = { 0L },
    readScrollEvents: (Long) -> List<ScrollEventFact> = { emptyList() },
): JSONObject {
    var executed = 0
    val swipeStartMs = nowUptimeMs()

    fun withExecuted(res: JSONObject): JSONObject = annotatePartialScrollError(res, executed)

    for (i in 0 until repetitions) {
        if (i > 0) {
            settle()
            if (isPaused()) return withExecuted(pausedError())
            if (!isLive() || !isPermitted()) return withExecuted(if (isPaused()) pausedError() else restrictedError())
            val refreshed = readFrame()
            if (isPaused()) return withExecuted(pausedError())
            if (!isLive() || !isPermitted()) return withExecuted(if (isPaused()) pausedError() else restrictedError())
            if (refreshed == null || !refreshed.sameWindow(initialFrame)) {
                return unverifiableScrollAfterInput(executed)
            }
        }
        if (isPaused()) return withExecuted(pausedError())
        if (!checkSafety()) return withExecuted(if (isPaused()) pausedError() else restrictedError())
        if (!isLive() || !isPermitted()) return withExecuted(if (isPaused()) pausedError() else restrictedError())
        currentCoroutineContext().ensureActive()
        if (!dispatchSwipe()) return withExecuted(if (isPaused()) pausedError() else unknownError())
        executed++
    }
    settle()
    if (isPaused()) return withExecuted(pausedError())
    if (!isLive() || !isPermitted()) return withExecuted(if (isPaused()) pausedError() else restrictedError())
    val finalRefreshed = readFrame()
    if (isPaused()) return withExecuted(pausedError())
    if (!isLive() || !isPermitted()) return withExecuted(if (isPaused()) pausedError() else restrictedError())
    if (finalRefreshed == null || !finalRefreshed.sameWindow(initialFrame)) {
        return unverifiableScrollAfterInput(executed)
    }
    val result =
        when (
            evaluateScrollProgress(
                initialFrame,
                finalRefreshed,
                step,
                viewportBox,
                viewportBox,
                readScrollEvents(swipeStartMs),
            )
        ) {
            ScrollProgressVerdict.Confirmed -> confirmedScrollResult(acceptedResult, executed)
            ScrollProgressVerdict.NoProgress,
            ScrollProgressVerdict.Unverifiable,
            ->
                unverifiableScrollProgressResult(
                    executed,
                    "Swipe input was sent, but axis-aligned movement was not observed in the accessibility tree.",
                )
        }
    return if (clampedFrom != null) result.put("clamped_from", clampedFrom) else result
}

internal fun resolvePreReadMode(callMode: String): String = callMode

// The native focus_app matcher strips both names. Python also treats NEXT LINE as whitespace.
private fun String.focusName() = trim { it.isWhitespace() || it == '\u0085' }.lowercase(Locale.ROOT)

internal fun <T> List<T>.singleLaunchTarget(
    request: JSONObject,
    visibleLabel: (T) -> String?,
    canControl: (T) -> Boolean,
): T? {
    val app = request.opt("app") as? String ?: return null
    if (request.opt("action") != "focus_app" || request.opt("raise_window") != true) {
        // Foreground inputs and older drivers retain their exact, untrimmed match.
        return singleOrNull { canControl(it) && visibleLabel(it).equals(app, ignoreCase = true) }
    }
    val name = app.focusName()
    if (name.isEmpty()) return null
    // A readable namesake is ambiguous even if only one of the two apps permits control.
    return singleOrNull { visibleLabel(it)?.focusName() == name }?.takeIf(canControl)
}

internal class NamedWindow<T>(
    val launch: T? = null,
    val failure: JSONObject? = null,
)

private val captureAliases = setOf("desktop", "screen", "fullscreen", "full screen", "all")

internal fun <T> List<T>.resolveNamedWindow(
    call: PhoneComputerCall,
    foreground: String?,
    pid: Int?,
    windowId: Long?,
    visibleLabel: (T) -> String?,
    canControl: (T) -> Boolean,
): NamedWindow<T> {
    val request = call.request
    val action = request.opt("action")
    if (call.after || action == "list_windows" || action == "list_apps") return NamedWindow()
    val name = (request.opt("app") as? String)?.focusName() ?: return NamedWindow()
    if (name.isEmpty() || foreground?.focusName() == name) return NamedWindow()
    if (action == "capture" && name in captureAliases) return NamedWindow()
    if (action != "focus_app") {
        // The driver fills call.args with IDs even when the user requested only an app name.
        val window = request.nativeInteger("window_id")
        val process = request.nativeInteger("pid")
        if (window != null && window > 0 && window == windowId) return NamedWindow()
        if (window == null && process != null && process > 0 && process == pid?.toLong()) return NamedWindow()
    }

    // The driver also accepts substrings. Never substitute a different window for a known exact name.
    val exact = count { visibleLabel(it)?.focusName() == name }
    if (exact > 1) {
        return NamedWindow(failure = computerFailure("no_window", "Multiple apps match this name. No window was selected."))
    }
    val launch =
        if (action == "focus_app" && requestsRaiseWindow(request)) {
            singleLaunchTarget(request, visibleLabel, canControl)
        } else {
            null
        }
    if (exact == 1 && launch?.let(visibleLabel)?.focusName() != name) {
        return NamedWindow(failure = computerFailure("no_window", "No window is available for the matching app."))
    }
    return NamedWindow(launch)
}

internal data class ListedAppEntry(
    val pkg: String,
    val label: String,
)

internal fun buildListAppsPayload(
    apps: List<ListedAppEntry>,
    pidForPackage: (String) -> Int,
    provenForegroundPackage: String?,
): JSONObject {
    val list = JSONArray()
    for (app in apps) {
        val item =
            JSONObject()
                .put("name", app.label.take(96))
                .put("pid", pidForPackage(app.pkg))
        if (provenForegroundPackage != null) {
            item.put("active", app.pkg == provenForegroundPackage)
        }
        list.put(item)
    }
    return JSONObject().put("apps", list)
}

internal fun resolvePixelCaptureFailure(
    paused: Boolean,
    isStale: Boolean,
    pausedError: () -> JSONObject,
    staleError: () -> JSONObject,
    restrictedError: () -> JSONObject,
): JSONObject =
    when {
        paused -> pausedError()
        isStale -> staleError()
        else -> restrictedError()
    }

internal const val LAUNCH_READY_TIMEOUT_MS = 5_000L
internal const val LAUNCH_READY_POLL_MS = 100L

internal sealed interface LaunchReadinessResult {
    data object Ready : LaunchReadinessResult

    data object Paused : LaunchReadinessResult

    data object Restricted : LaunchReadinessResult

    data object TakenOver : LaunchReadinessResult

    data object TimedOut : LaunchReadinessResult
}

internal fun launchOutcomeUnconfirmed(takenOver: Boolean = false): JSONObject =
    computerFailure(
        code = "timeout_outcome_unknown",
        message =
            if (takenOver) {
                "Launch was sent, but another window took the foreground before the requested app became ready."
            } else {
                "Launch was sent, but the requested app window was not confirmed ready in the foreground before timeout."
            },
    ).put("effect", "unverifiable")
        .put("verified", false)
        .put("target_selected", false)

internal suspend fun awaitLaunchTargetReady(
    timeoutMs: Long = LAUNCH_READY_TIMEOUT_MS,
    pollIntervalMs: Long = LAUNCH_READY_POLL_MS,
    isPaused: () -> Boolean,
    isLive: () -> Boolean,
    isTargetControlAllowed: () -> Boolean,
    observeForeground: () -> LaunchForegroundObservation,
    nowUptimeMs: () -> Long,
    awaitSignal: suspend (maxWaitMs: Long) -> Unit,
): LaunchReadinessResult {
    val deadlineMs = nowUptimeMs() + timeoutMs.coerceAtLeast(0L)
    while (true) {
        currentCoroutineContext().ensureActive()
        if (isPaused()) return LaunchReadinessResult.Paused
        if (!isLive() || !isTargetControlAllowed()) return LaunchReadinessResult.Restricted
        val obs = observeForeground()
        if (isPaused()) return LaunchReadinessResult.Paused
        if (!isLive() || !isTargetControlAllowed()) return LaunchReadinessResult.Restricted
        when (obs) {
            LaunchForegroundObservation.TargetReady -> return LaunchReadinessResult.Ready
            LaunchForegroundObservation.TargetBlocked -> return LaunchReadinessResult.Restricted
            LaunchForegroundObservation.OtherForegroundTakenOver -> return LaunchReadinessResult.TakenOver
            LaunchForegroundObservation.Pending -> Unit
        }
        val remainingMs = deadlineMs - nowUptimeMs()
        if (remainingMs <= 0L) return LaunchReadinessResult.TimedOut
        awaitSignal(minOf(pollIntervalMs.coerceAtLeast(1L), remainingMs))
    }
}

internal fun shouldCaptureVisualSafetyPixels(
    mode: String,
    canCapture: Boolean,
): Boolean = canCapture && mode != "ax"

internal fun shouldRetryEmptyAxCapture(frame: PhoneFrame): Boolean =
    frame.elements.isEmpty() && frame.redactedBoxes.isEmpty() && !frame.hasVisibleEditable

internal fun shouldIncludeWireScreenshot(
    mode: String,
    includeScreenshotArg: Any?,
): Boolean = mode == "vision" || (mode != "ax" && includeScreenshotArg != false)

private fun PhoneComputerCall.isViewlessBatchFollowUp(): Boolean =
    batchStep &&
        name in setOf("type_text", "set_value", "press_key", "scroll") &&
        !args.has("element_index") &&
        !args.has("from_element") &&
        !args.has("to_element") &&
        !args.has("x") &&
        !args.has("y") &&
        !args.has("from_x") &&
        !args.has("from_y") &&
        !args.has("to_x") &&
        !args.has("to_y")

internal class ScreenGuideSession(
    private val service: PhoneAssistService,
    val source: GuideSource,
    val grant: GuideGrant,
    val autonomous: Boolean = false,
) {
    private val gateway = source.account.api.nativeGateway
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val deviceId = UUID.randomUUID().toString()
    private val notice = GuideNotice(service, ::pause, ::resume, ::stop)
    private val reader = ScreenGuideReader(service, this, ::covered)
    private val views = LinkedHashMap<PhoneCallScope, PhoneComputerView>()
    private val pauseWaiters = mutableListOf<() -> Unit>()
    private val launchWaiters = mutableListOf<() -> Unit>()
    private val appIds = mutableMapOf<String, Int>()
    private var apps: List<PhoneAssistTarget>? = null
    private var homePackages: Set<String> = emptySet()
    private var access: PhoneComputerAccess? = null
    private var lease: (() -> Boolean)? = null
    private var commandDeadline: PhoneComputerDeadline? = null
    private val engagedTurns = LinkedHashMap<PhoneCallScope, Long>()
    private var activeLeaseOwner: PhoneCallScope? = null
    private var lastTouchYieldState: TouchYieldState? = null

    @Volatile
    private var closed = false

    private val paused: Boolean get() = service.touchYield.isPaused
    private var nextCapture = 0L
    private var acting = false
    private var imaging = false
    val canCapture get() = imaging && live()
    val handsOn get() = acting && live()
    val followsWindows get() = live()

    private fun live() =
        !closed &&
            !paused &&
            service.grantPermits(this) &&
            source.authorized() &&
            DashboardSessions.get(service).account === source.account &&
            lease?.invoke() == true

    /** Call immediately before each Android input, including every step of a repeated gesture. */
    internal fun beginInput(): Boolean = live() && commandDeadline?.beginInput() != false

    private fun covered(rect: Rect) = SessionBubbleHost.covers(rect)

    private fun stop() = service.closeTask(this)

    fun onArrived(pauseRecord: GuidePauseRecord? = null) {
        if (!source.authorized()) return service.closeTask(this, userInitiated = false)
        if (access == null) {
            val registration =
                PhoneComputerAccess(
                    owner = source.account.storage.identity,
                    profile = source.profile,
                    deviceId = deviceId,
                    access = source.access,
                    onTurnEnded = ::onTurnEnded,
                    onBridgeReplaced = ::onBridgeReplaced,
                    handle = ::handleForBridge,
                )
            access = registration
            registration.register()
        }
        service.touchYield.onSessionStarted(standby = autonomous, pauseRecord = pauseRecord)
    }

    // New chat connections announce access on open. Only refresh already connected
    // sessions here. A dropped connection must not cancel the user's local grant.
    private fun sync() {
        scope.launch {
            if (source.authorized()) gateway.refreshConnectedPhone(source.profile)
        }
    }

    private fun revoke() {
        access?.close()
        access = null
        views.clear()
        // The suspended handler still owns this (now invalid) lease until its
        // finally block. A quick resume must not lend a new call's lease to it.
        sync()
    }

    private fun pause() {
        if (closed || paused) return
        service.touchYield.pause(GuidePauseReason.Manual)
    }

    private fun resume() {
        if (!service.resumeGuide(expectedToken = this) && !closed && paused) {
            // The previous notification ticket was consumed even when restoring permission failed.
            notice.update(paused = true, watching = false, active = false, pauseReason = service.guidePauseReason)
        }
    }

    internal fun resumeFromUser(): Boolean {
        if (closed || !paused) return false
        if (!source.authorized()) {
            service.closeTask(this, userInitiated = false)
            return false
        }
        if (access == null) {
            val registration =
                PhoneComputerAccess(
                    owner = source.account.storage.identity,
                    profile = source.profile,
                    deviceId = deviceId,
                    access = source.access,
                    onTurnEnded = ::onTurnEnded,
                    onBridgeReplaced = ::onBridgeReplaced,
                    handle = ::handleForBridge,
                )
            access = registration
            registration.register()
        }
        return service.touchYield.resume(standby = autonomous && engagedTurns.isEmpty())
    }

    private fun drainPauseWaiters() {
        val snapshot =
            synchronized(pauseWaiters) {
                pauseWaiters.toList().also { pauseWaiters.clear() }
            }
        snapshot.forEach { it() }
        drainLaunchWaiters()
    }

    private fun drainLaunchWaiters() {
        val snapshot =
            synchronized(launchWaiters) {
                launchWaiters.toList().also { launchWaiters.clear() }
            }
        snapshot.forEach { it() }
    }

    internal fun onWindowStateChanged() {
        drainLaunchWaiters()
    }

    internal suspend fun awaitLaunchSignal(maxWaitMs: Long) {
        if (maxWaitMs <= 0L || paused || closed || !live()) return
        var registeredWaiter: (() -> Unit)? = null
        try {
            withTimeoutOrNull(maxWaitMs) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val resumed = AtomicBoolean(false)
                    val waiter: () -> Unit = {
                        if (resumed.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(Unit)
                        }
                    }
                    registeredWaiter = waiter
                    synchronized(launchWaiters) { launchWaiters.add(waiter) }
                    cont.invokeOnCancellation {
                        synchronized(launchWaiters) { launchWaiters.remove(waiter) }
                    }
                    if (paused || closed || !live()) {
                        synchronized(launchWaiters) { launchWaiters.remove(waiter) }
                        waiter()
                    }
                }
            }
        } finally {
            registeredWaiter?.let { waiter -> synchronized(launchWaiters) { launchWaiters.remove(waiter) } }
        }
    }

    internal fun onTouchYieldStateChanged(state: TouchYieldState) {
        val previous = lastTouchYieldState
        lastTouchYieldState = state
        if (closed || !state.active) return
        access?.onTouchYieldStateChanged(state)
        if (state.paused) {
            // Keep PhoneComputerAccess registered while paused so subsequent screen calls receive
            // paused_by_user without disrupting unrelated non-screen tasks or session progress.
            views.clear()
            notice.update(paused = true, watching = false, active = false, pauseReason = state.pauseReason)
            drainPauseWaiters()
        } else if (lease == null) {
            notice.update(paused = false, watching = false, active = false, pauseReason = null)
        }
        // A restored pause must answer new requests with paused_by_user from the first call.
        if (previous == null || !previous.active || previous.paused && !state.paused) sync()
    }

    internal fun onBridgeReplaced(
        oldBridgeId: Long,
        newBridgeId: Long,
    ) {
        scope.launch(Dispatchers.Main) {
            if (closed || !autonomous) return@launch
            rebindAutonomousTurnsBridge(engagedTurns, oldBridgeId, newBridgeId)
        }
    }

    internal fun onTurnEnded(
        sessionId: String?,
        completedScope: PhoneCallScope?,
        bridgeId: Long = 0L,
    ) {
        scope.launch(Dispatchers.Main) {
            val decision =
                resolveAutonomousTurnEnd(
                    closed = closed,
                    autonomous = autonomous,
                    paused = paused,
                    engagedTurns = engagedTurns,
                    sessionId = sessionId,
                    completedScope = completedScope,
                    bridgeId = bridgeId,
                    leaseActive = lease?.invoke() == true,
                    activeLeaseOwner = activeLeaseOwner,
                )
            if (decision.removedTurns.isEmpty()) return@launch
            decision.removedTurns.forEach { finished ->
                engagedTurns.remove(finished)
                views.remove(finished)
            }
            if (decision.enterStandby) {
                service.touchYield.enterStandby()
            }
        }
    }

    fun onClosed() {
        if (closed) return
        closed = true
        engagedTurns.clear()
        activeLeaseOwner = null
        lastTouchYieldState = null
        service.touchYield.onSessionStopped()
        drainPauseWaiters()
        revoke()
        notice.close()
    }

    private fun pausedError() = pausedByUserFailure(service.guidePauseReason)

    private fun pausedOr(fallback: () -> JSONObject): JSONObject = if (paused) pausedError() else fallback()

    private fun unavailable() = computerFailure("no_window", "No permitted foreground window is available.")

    private fun stale() = computerFailure("stale_element", "This view is no longer current.")

    private fun restricted() = computerFailure("not_allowed", "Unavailable in this app or screen.")

    private fun secondaryReadFailure(reason: ScreenReadRejection): JSONObject =
        when (resolveSecondaryReadRejectionCode(reason)) {
            "not_allowed" -> pausedOr(::restricted)
            else -> pausedOr(::stale)
        }

    private fun unknown() =
        if (commandDeadline?.inputSubmitted == false) {
            restricted()
        } else {
            computerFailure("timeout_outcome_unknown", "Input may have arrived. The outcome is unknown.")
        }

    private fun accepted() = JSONObject().put("ok", true).put("message", "Action accepted by Android.")

    private fun pid(pkg: String) = appIds.getOrPut(pkg) { appIds.size + 1 }

    private fun title(pkg: String): String = appLabel(pkg).take(96)

    private fun appLabel(pkg: String): String =
        apps?.firstOrNull { it.pkg == pkg }?.label
            ?: when {
                pkg == service.packageName -> "Hermes"
                pkg == "com.android.systemui" -> "系统界面"
                pkg == "com.android.settings" -> "系统设置"
                pkg in homePackages -> "主屏幕 (Desktop)"
                else -> "Android"
            }

    private suspend fun allowedApps(): List<PhoneAssistTarget> {
        apps?.let { return it }
        val (result, homes) =
            withContext(Dispatchers.IO) {
                val targets =
                    phoneAssistTargets(
                        service,
                        allowSelfApp = grant.allowSelfApp,
                        allowSystemUi = grant.allowSystemUi,
                    ).filter { grant.canRead(it.pkg) }
                targets to phoneAssistHomePackages(service)
            }
        if (!live()) return emptyList()
        apps = result
        homePackages = homes
        return result
    }

    private suspend fun handle(
        owner: PhoneCallScope,
        call: PhoneComputerCall,
        valid: () -> Boolean,
    ): JSONObject = handleForBridge(owner, call, valid, 0L)

    private suspend fun handleForBridge(
        owner: PhoneCallScope,
        call: PhoneComputerCall,
        valid: () -> Boolean,
        bridgeId: Long,
    ): JSONObject {
        if (lease != null || closed || !valid()) return restricted()
        if (!service.grantPermits(this, force = true)) return restricted()
        if (paused) return pausedError()
        lease = valid
        commandDeadline = call.deadline
        activeLeaseOwner = owner
        try {
            if (paused) return pausedError()
            if (!live()) return restricted()
            if (autonomous) {
                engagedTurns[owner] = bridgeId
                service.touchYield.engage()
            }
            val params = call.args
            acting = call.name !in setOf("list_windows", "list_apps", "get_window_state", "get_desktop_state")
            imaging =
                call.mode != "ax" &&
                (
                    call.name.startsWith("get_") ||
                        ((call.name == "click" || call.name == "double_click") && params.has("x")) ||
                        (call.name == "drag" && params.has("from_x"))
                )
            notice.update(paused = false, watching = true, active = acting)
            if (call.name == "list_apps") {
                val allowed = allowedApps()
                if (paused) return pausedError()
                if (!live()) return pausedOr(::restricted)
                val activePkg = service.peekAuthorizedForegroundPackage(this)
                if (paused) return pausedError()
                if (!live()) return pausedOr(::restricted)
                return buildListAppsPayload(allowed.map { ListedAppEntry(it.pkg, it.label) }, ::pid, activePkg)
            }
            if (call.name == "bring_to_front") return launchApp(call)
            if (call.name == "get_window_state" || call.name == "get_desktop_state") {
                views.keys.removeAll { it.session == owner.session }
            }
            if (call.after) delay(270)
            if (paused) return pausedError()
            val focus = foreground(wait = call.after || call.name == "list_windows")
            if (paused) return pausedError()
            val page = (focus as? ForegroundFocusOutcome.Window)?.window
            if (call.name == "list_windows") return windows(page, call)
            if (page == null || !live()) {
                val reason =
                    when {
                        !live() -> ScreenReadRejection.Restricted
                        focus is ForegroundFocusOutcome.Rejected -> focus.reason
                        else -> ScreenReadRejection.Unavailable
                    }
                return when (resolveScreenReadRejectionCode(reason)) {
                    "not_allowed" -> pausedOr(::restricted)
                    else -> pausedOr(::unavailable)
                }
            }
            val available = allowedApps()
            if (paused) return pausedError()
            if (call.request.has("app")) available.namedWindow(call, page).failure?.let { return it }
            val frame =
                when (val outcome = reader.readWithOutcome()) {
                    is ScreenReadOutcome.Frame -> outcome.frame
                    is ScreenReadOutcome.Rejected ->
                        return when (resolveScreenReadRejectionCode(outcome.reason)) {
                            "not_allowed" -> pausedOr(::restricted)
                            else -> pausedOr(::unavailable)
                        }
                }
            if (paused) return pausedError()
            if (!live() || frame.packageName != page.pkg || frame.window != page.id) return pausedOr(::stale)
            if (call.name == "get_window_state" || call.name == "get_desktop_state") {
                if (call.name == "get_window_state" && !call.after && !matches(params, frame)) return stale()
                val effectiveMode = resolvePreReadMode(call.mode)
                imaging = effectiveMode != "ax"
                return capture(owner, call, frame, effectiveMode)
            }
            val seen =
                if (call.isViewlessBatchFollowUp()) {
                    views.remove(owner)
                    if (!matches(params, frame)) return stale()
                    null
                } else {
                    val cached = views.remove(owner) ?: return stale()
                    if (!cached.frame.sameWindow(frame) || !matches(params, frame)) return stale()
                    cached
                }
            if (!grant.canControl(page.pkg)) return restricted()
            return apply(call, seen, frame)
        } finally {
            lease = null
            commandDeadline = null
            activeLeaseOwner = null
            acting = false
            imaging = false
            if (!closed) {
                service.guideFocus(this)
                notice.update(paused, watching = false, active = false, pauseReason = service.guidePauseReason)
            }
        }
    }

    private suspend fun foreground(wait: Boolean): ForegroundFocusOutcome {
        val attempts = foregroundReadAttempts(wait)
        val stepDelayMs = foregroundReadStepDelayMs(wait)
        var lastRejection = ScreenReadRejection.Unavailable
        repeat(attempts) { i ->
            if (i > 0) delay(stepDelayMs)
            if (paused) return ForegroundFocusOutcome.Rejected(ScreenReadRejection.Unavailable)
            if (!live()) return ForegroundFocusOutcome.Rejected(ScreenReadRejection.Restricted)
            when (val focus = service.guideFocusWithOutcome(this, acquire = true)) {
                is ForegroundFocusOutcome.Window -> return focus
                is ForegroundFocusOutcome.Rejected ->
                    lastRejection = mergeForegroundRejection(lastRejection, focus.reason)
            }
        }
        return ForegroundFocusOutcome.Rejected(lastRejection)
    }

    private fun matches(
        args: JSONObject,
        frame: PhoneFrame,
    ): Boolean =
        args.nativeInteger("pid") == pid(frame.packageName).toLong() &&
            (!args.has("window_id") || args.nativeInteger("window_id") == frame.window.toLong() + 1L)

    private fun List<PhoneAssistTarget>.launcherFor(request: JSONObject) =
        singleLaunchTarget(request, { if (grant.canRead(it.pkg)) it.label else null }) { grant.canControl(it.pkg) }

    private fun List<PhoneAssistTarget>.namedWindow(
        call: PhoneComputerCall,
        page: GuideWindow?,
    ) = resolveNamedWindow(
        call,
        page?.let { appLabel(it.pkg) },
        page?.let { appIds[it.pkg] },
        page?.let { it.id + 1L },
        { it.label },
        { grant.canControl(it.pkg) },
    )

    private suspend fun windows(
        page: GuideWindow?,
        call: PhoneComputerCall,
    ): JSONObject {
        val list = JSONArray()
        val available = allowedApps()
        if (paused) return pausedError()
        val target = available.namedWindow(call, page)
        target.failure?.let { return it }
        val launch = target.launch
        if (page != null) {
            list.put(
                JSONObject()
                    .put("pid", pid(page.pkg))
                    .put("window_id", page.id + 1L)
                    .put("app_name", title(page.pkg))
                    .put("title", title(page.pkg))
                    .put("is_on_screen", true),
            )
        }
        if (launch != null && launch.pkg != page?.pkg) {
            list.put(
                JSONObject()
                    .put("pid", pid(launch.pkg))
                    .put("window_id", launcherWindow(launch.pkg))
                    .put("app_name", launch.label)
                    .put("title", launch.label)
                    .put("is_on_screen", false),
            )
        }
        return JSONObject().put("windows", list)
    }

    private fun launcherWindow(pkg: String) = 1_000_000L + pid(pkg)

    private suspend fun launchApp(call: PhoneComputerCall): JSONObject {
        if (!call.request.has("app")) {
            if (
                call.request.opt("action") == "focus_app" ||
                call.request.opt("bring_to_front") != true ||
                call.request.opt("delivery_mode") != "foreground"
            ) {
                return restricted()
            }
            if (paused) return pausedError()
            if (!live()) return pausedOr(::restricted)
            val front =
                when (val focus = foreground(false)) {
                    is ForegroundFocusOutcome.Window -> focus.window
                    is ForegroundFocusOutcome.Rejected -> return secondaryReadFailure(focus.reason)
                }
            if (paused) return pausedError()
            if (!live()) return pausedOr(::restricted)
            if (
                call.args.nativeInteger("pid") != pid(front.pkg).toLong() ||
                (call.args.has("window_id") && call.args.nativeInteger("window_id") != front.id + 1L)
            ) {
                return stale()
            }
            if (!grant.canControl(front.pkg)) return restricted()
            return accepted()
        }
        if (call.request.opt("app") !is String) return restricted()
        val target =
            withContext(Dispatchers.IO) {
                phoneAssistTargets(
                    service,
                    allowSelfApp = grant.allowSelfApp,
                    allowSystemUi = grant.allowSystemUi,
                ).launcherFor(call.request)
            } ?: return pausedOr(::restricted)
        if (paused) return pausedError()
        if (!live() || call.args.nativeInteger("pid") != pid(target.pkg).toLong()) return pausedOr(::stale)
        val window = call.args.nativeInteger("window_id")
        if (window != launcherWindow(target.pkg)) {
            val front =
                when (val focus = foreground(false)) {
                    is ForegroundFocusOutcome.Window -> focus.window
                    is ForegroundFocusOutcome.Rejected -> return secondaryReadFailure(focus.reason)
                }
            if (front.pkg != target.pkg || front.id + 1L != window) return pausedOr(::stale)
            return accepted()
        }
        if (paused) return pausedError()
        if (!live() || !grant.canControl(target.pkg)) return pausedOr(::restricted)
        val baseline =
            when (val preLaunch = service.prepareLaunchForeground(this, target.pkg)) {
                PreLaunchForegroundDecision.AlreadyReady -> return accepted()
                PreLaunchForegroundDecision.Blocked -> return pausedOr(::restricted)
                PreLaunchForegroundDecision.TakenOverBeforeLaunch -> return pausedOr(::stale)
                is PreLaunchForegroundDecision.Proceed -> preLaunch.baseline
            }
        if (paused) return pausedError()
        if (!live() || !grant.canControl(target.pkg)) return pausedOr(::restricted)
        val token = service.touchYield.beginAction(ScreenActionKind.AppLaunch, target.pkg)
        try {
            if (!beginInput()) {
                service.touchYield.cancelAction(token)
                return pausedOr(::restricted)
            }
            target.launch(service)
            service.touchYield.finishAction(token)
        } catch (_: RuntimeException) {
            service.touchYield.cancelAction(token)
            return pausedOr(::unavailable)
        }
        return when (
            awaitLaunchTargetReady(
                isPaused = { paused },
                isLive = ::live,
                isTargetControlAllowed = { grant.canControl(target.pkg) },
                observeForeground = { service.observeLaunchForeground(this, target.pkg, baseline) },
                nowUptimeMs = SystemClock::uptimeMillis,
                awaitSignal = ::awaitLaunchSignal,
            )
        ) {
            LaunchReadinessResult.Ready -> accepted()
            LaunchReadinessResult.Paused -> pausedError()
            LaunchReadinessResult.Restricted -> pausedOr(::restricted)
            LaunchReadinessResult.TakenOver -> launchOutcomeUnconfirmed(takenOver = true)
            LaunchReadinessResult.TimedOut -> launchOutcomeUnconfirmed(takenOver = false)
        }
    }

    private suspend fun capture(
        owner: PhoneCallScope,
        call: PhoneComputerCall,
        frame: PhoneFrame,
        mode: String = call.mode,
    ): JSONObject {
        views.remove(owner)
        val maxElements = (call.args.nativeInteger("max_elements") ?: 100L).coerceIn(1, 250).toInt()
        var activeFrame = frame
        var activeCount =
            if (mode == "vision") {
                0
            } else {
                minOf(activeFrame.elements.size, maxElements)
            }
        val includeWireScreenshot = shouldIncludeWireScreenshot(mode, call.args.opt("include_screenshot"))
        val needSafetyPixels = shouldCaptureVisualSafetyPixels(mode, canCapture)
        if (mode == "ax" && !needSafetyPixels && activeCount == 0 && shouldRetryEmptyAxCapture(activeFrame)) {
            run poll@{
                repeat(5) {
                    delay(300L)
                    if (paused) return pausedError()
                    if (!live()) return pausedOr(::stale)
                    val refreshed =
                        when (val outcome = reader.readWithOutcome()) {
                            is ScreenReadOutcome.Frame -> outcome.frame
                            is ScreenReadOutcome.Rejected -> return secondaryReadFailure(outcome.reason)
                        }
                    if (!refreshed.sameWindow(activeFrame)) return pausedOr(::stale)
                    val refreshedCount = minOf(refreshed.elements.size, maxElements)
                    if (refreshedCount > 0 || refreshed.redactedBoxes.isNotEmpty() || refreshed.hasVisibleEditable) {
                        activeFrame = refreshed
                        activeCount = refreshedCount
                        return@poll
                    }
                }
            }
        }
        val captureResult =
            if (needSafetyPixels) {
                capturePixels(
                    activeFrame,
                    if (includeWireScreenshot || mode == "som") activeCount else 0,
                    mark = includeWireScreenshot && mode == "som",
                    allowSamePackageTooltip = true,
                    encodePng = includeWireScreenshot,
                )
            } else {
                null
            }
        if (needSafetyPixels) {
            when (captureResult) {
                is PixelCapture.Captured -> Unit
                PixelCapture.Stale -> return resolvePixelCaptureFailure(paused, true, ::pausedError, ::stale, ::restricted)
                PixelCapture.Restricted, null -> return resolvePixelCaptureFailure(paused, false, ::pausedError, ::stale, ::restricted)
            }
        }
        val captured = captureResult as? PixelCapture.Captured
        val latest =
            when (val outcome = reader.readWithOutcome()) {
                is ScreenReadOutcome.Frame -> outcome.frame
                is ScreenReadOutcome.Rejected -> return secondaryReadFailure(outcome.reason)
            }
        if (!live() || !latest.sameWindow(activeFrame)) return pausedOr(::stale)
        if (captured == null && activeCount == 0) {
            if (mode == "ax") {
                val sensitive =
                    activeFrame.redactedBoxes.isNotEmpty() ||
                        activeFrame.hasVisibleEditable ||
                        latest.redactedBoxes.isNotEmpty() ||
                        latest.hasVisibleEditable
                if (sensitive) {
                    Log.w(CAPTURE_LOG_TAG, "capture_restricted reason=sensitive_empty_ax_tree elapsedMs=0 size=0x0")
                    return restricted()
                }
                Log.w(CAPTURE_LOG_TAG, "capture_empty_ax_tree elapsedMs=0 size=0x0")
                return computerFailure(
                    "view_not_ready",
                    "The foreground window currently exposes no readable accessibility elements.",
                )
            }
            Log.w(CAPTURE_LOG_TAG, "capture_restricted reason=no_pixels_and_zero_count elapsedMs=0 size=0x0")
            return restricted()
        }
        val view =
            PhoneComputerView(
                activeFrame,
                pid(activeFrame.packageName),
                pixels = captured?.pixels,
                count = activeCount,
                mode = mode,
            )
        views.keys.removeAll { it.session == owner.session }
        if (views.size >= 8) views.remove(views.keys.first())
        views[owner] = view
        return view.encode(title(activeFrame.packageName), if (includeWireScreenshot) captured?.png else null, mode)
    }

    private suspend fun picture(
        frame: PhoneFrame,
        count: Int,
        mark: Boolean,
        allowSamePackageTooltip: Boolean = false,
    ): PhonePixels? =
        when (val result = capturePixels(frame, count, mark, allowSamePackageTooltip, encodePng = false)) {
            is PixelCapture.Captured -> result.pixels
            PixelCapture.Stale, PixelCapture.Restricted -> null
        }

    private sealed interface PixelCapture {
        class Captured(
            val pixels: PhonePixels,
            val png: String,
        ) : PixelCapture

        data object Stale : PixelCapture

        data object Restricted : PixelCapture
    }

    private fun captureRestrictedReason(fallback: String): String = if (paused) "paused" else fallback

    private fun logCaptureRestricted(
        reason: String,
        startMs: Long,
        width: Int = 0,
        height: Int = 0,
    ) {
        Log.w(
            CAPTURE_LOG_TAG,
            "capture_restricted reason=$reason elapsedMs=${SystemClock.uptimeMillis() - startMs} size=${width}x$height",
        )
    }

    private suspend fun capturePixels(
        frame: PhoneFrame,
        count: Int,
        mark: Boolean,
        allowSamePackageTooltip: Boolean = false,
        encodePng: Boolean = true,
        verifyBoxes: Collection<GuideVisualBox> = emptyList(),
    ): PixelCapture {
        val startMs = SystemClock.uptimeMillis()
        val wait = nextCapture - startMs
        if (wait > 0L) delay(wait)
        if (!live() || !canCapture) {
            logCaptureRestricted(captureRestrictedReason("not_live_or_no_capture"), startMs)
            return PixelCapture.Restricted
        }
        val before =
            reader.read() ?: run {
                logCaptureRestricted(captureRestrictedReason("reader_null"), startMs)
                return PixelCapture.Restricted
            }
        if (!before.sameWindow(frame)) return PixelCapture.Stale
        val firstProof =
            service.visualEvidence(
                this,
                null,
                viewport = true,
                allowSamePackageTooltip = allowSamePackageTooltip,
            ) ?: run {
                logCaptureRestricted(captureRestrictedReason("visual_evidence_null"), startMs)
                return PixelCapture.Restricted
            }
        var activeRead = before
        var proof = firstProof
        var area = proof.geometry.visible
        nextCapture = SystemClock.uptimeMillis() + 360L
        var imgResult = service.selectedImageDetailed(proof, area)
        if (imgResult is SelectedImageResult.Failed && imgResult.retryable && live() && canCapture) {
            // Post-transition calls (e.g. immediately after ACTION_SEND) may briefly stall or mismatch geometry; retry once.
            delay(imgResult.retryDelayMs)
            if (!live() || !canCapture) {
                logCaptureRestricted(captureRestrictedReason("not_live_or_no_capture"), startMs)
                return PixelCapture.Restricted
            }
            val retryRead =
                reader.read() ?: run {
                    logCaptureRestricted(captureRestrictedReason("reader_null"), startMs)
                    return PixelCapture.Restricted
                }
            if (!retryRead.sameWindow(frame)) return PixelCapture.Stale
            val retryProof =
                service.visualEvidence(
                    this,
                    null,
                    viewport = true,
                    allowSamePackageTooltip = allowSamePackageTooltip,
                ) ?: run {
                    logCaptureRestricted(captureRestrictedReason("visual_evidence_null"), startMs)
                    return PixelCapture.Restricted
                }
            activeRead = retryRead
            proof = retryProof
            area = retryProof.geometry.visible
            nextCapture = SystemClock.uptimeMillis() + 360L
            imgResult = service.selectedImageDetailed(proof, area)
        }
        val image =
            when (imgResult) {
                is SelectedImageResult.Ready -> imgResult.bitmap
                is SelectedImageResult.Failed -> {
                    logCaptureRestricted(
                        captureRestrictedReason("selected_image_null:${imgResult.reason}"),
                        startMs,
                        area.width,
                        area.height,
                    )
                    return PixelCapture.Restricted
                }
            }
        return try {
            val hasVisibleEditable =
                before.hasVisibleEditable || activeRead.hasVisibleEditable || proof.hasVisibleEditable || frame.hasVisibleEditable
            val encoded =
                when (
                    val encodeResult =
                        image.encodePhoneViewDetailed(
                            frame,
                            area,
                            count,
                            mark,
                            hasVisibleEditable,
                            encodePng = encodePng,
                            verifyBoxes = verifyBoxes,
                        )
                ) {
                    is PhoneViewEncodeResult.Encoded -> encodeResult
                    is PhoneViewEncodeResult.Failed -> {
                        logCaptureRestricted(captureRestrictedReason(encodeResult.reason), startMs, image.width, image.height)
                        return PixelCapture.Restricted
                    }
                }
            val after =
                service.visualEvidence(
                    this,
                    null,
                    viewport = true,
                    allowSamePackageTooltip = allowSamePackageTooltip,
                )
            when {
                !live() || !canCapture || after == null -> {
                    val fallback = if (!live() || !canCapture) "not_live_or_no_capture" else "post_evidence_null"
                    logCaptureRestricted(captureRestrictedReason(fallback), startMs, image.width, image.height)
                    PixelCapture.Restricted
                }
                !after.sameWindowAndSecurity(proof) -> PixelCapture.Stale
                else -> PixelCapture.Captured(encoded.pixels, encoded.png)
            }
        } finally {
            image.recycle()
        }
    }

    private suspend fun apply(
        call: PhoneComputerCall,
        seen: PhoneComputerView?,
        liveFrame: PhoneFrame,
    ): JSONObject {
        val args = call.args
        if (call.name == "drag") return drag(seen ?: return stale(), args, liveFrame)
        val index = args.nativeInteger("element_index")
        val item =
            if (index != null) {
                (seen ?: return stale()).locate(index, args.opt("element_token") as? String) ?: return stale()
            } else {
                null
            }
        val step: PhoneStep
        val target: PhoneElement
        var text: String? = null
        when (call.name) {
            "click" -> {
                val requiredSeen = seen ?: return stale()
                if (args.optString("button", "left") == "right") return longClick(requiredSeen, item, args, liveFrame)
                if (item == null) return clickAt(requiredSeen, args, liveFrame)
                val liveIdx = locateTargetElementIndex(item, liveFrame.elements) ?: return stale()
                target = liveFrame.elements[liveIdx]
                step = if (target.role == PhoneRole.Editor) PhoneStep.Focus else PhoneStep.Open
                if (target.role != item.role) return stale()
                if (step !in item.steps) return restricted()
                if (step !in target.steps) return stale()
                if (step == PhoneStep.Open) {
                    val box = target.box() ?: return stale()
                    val px = box.left + box.width / 2
                    val py = box.top + box.height / 2
                    if (hasForbiddenVisualOverlap(liveFrame, requiredSeen.pixels, px, py, box, target.checkable)) {
                        return restricted()
                    }
                    when (
                        verifyElementGesturePixels(
                            liveFrame,
                            requiredSeen.pixels,
                            listOf(GestureTarget(px, py, box, target.label, target.checkable)),
                        )
                    ) {
                        PixelCheck.Verified -> Unit
                        PixelCheck.Stale -> return resolvePixelCaptureFailure(paused, true, ::pausedError, ::stale, ::restricted)
                        PixelCheck.Restricted -> return resolvePixelCaptureFailure(paused, false, ::pausedError, ::stale, ::restricted)
                    }
                }
            }
            "double_click" -> return doubleClick(seen ?: return stale(), item, args, liveFrame)
            "scroll" -> return scroll(liveFrame, item, args)
            "press_key" -> {
                val key = args.optString("key").lowercase(Locale.ROOT)
                if (paused) return pausedError()
                if (!service.permitsControl(this, PhoneStep.Open, liveFrame.packageName, liveFrame.window) || !live()) {
                    return pausedOr(::restricted)
                }
                return when (key) {
                    "back", "escape", "esc" ->
                        performTrackedGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK, liveFrame.packageName, liveFrame.window)
                    "home" ->
                        performTrackedGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME, liveFrame.packageName, liveFrame.window)
                    "recents", "overview" ->
                        performTrackedGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS, liveFrame.packageName, liveFrame.window)
                    "enter", "return" -> {
                        if (!grant.fill) return restricted()
                        val seenPixels = seen?.pixels
                        val safe =
                            if (seenPixels != null || call.mode == "ax") {
                                verifyDestructiveSafe(liveFrame, seenPixels, targetLabel = null)
                            } else {
                                val prevImaging = imaging
                                imaging = true
                                try {
                                    when (
                                        val cap =
                                            capturePixels(
                                                liveFrame,
                                                0,
                                                false,
                                                allowSamePackageTooltip = false,
                                                encodePng = false,
                                            )
                                    ) {
                                        is PixelCapture.Captured -> {
                                            val latest = reader.read() ?: return pausedOr(::restricted)
                                            if (!latest.sameWindow(liveFrame)) return pausedOr(::stale)
                                            !isDestructiveScreen(latest, cap.pixels)
                                        }
                                        PixelCapture.Stale ->
                                            return resolvePixelCaptureFailure(paused, true, ::pausedError, ::stale, ::restricted)
                                        PixelCapture.Restricted ->
                                            return resolvePixelCaptureFailure(paused, false, ::pausedError, ::stale, ::restricted)
                                    }
                                } finally {
                                    imaging = prevImaging
                                }
                            }
                        if (paused) return pausedError()
                        if (!safe) return restricted()
                        val editorBounds =
                            liveFrame.elements
                                .firstOrNull { it.focused }
                                ?.box()
                                ?.toTouchYieldBounds()
                        val token =
                            service.touchYield.beginAction(
                                ScreenActionKind.TextInput,
                                liveFrame.packageName,
                                editorBounds,
                                windowId = liveFrame.window,
                            )
                        val outcome =
                            try {
                                reader.imeEnter(liveFrame)
                            } catch (error: RuntimeException) {
                                service.touchYield.cancelAction(token)
                                throw error
                            }
                        when (outcome) {
                            PhoneSubmission.Accepted, PhoneSubmission.Unconfirmed -> service.touchYield.finishAction(token)
                            PhoneSubmission.Stale, PhoneSubmission.NeedsReverify -> service.touchYield.cancelAction(token)
                        }
                        when (outcome) {
                            PhoneSubmission.Accepted -> accepted()
                            PhoneSubmission.Stale, PhoneSubmission.NeedsReverify -> pausedOr(::stale)
                            PhoneSubmission.Unconfirmed -> pausedOr(::unknown)
                        }
                    }
                    else -> restricted()
                }
            }
            "type_text", "set_value" -> {
                step = PhoneStep.Insert
                target = item ?: liveFrame.elements.singleOrNull { it.focused && step in it.steps } ?: return restricted()
                text = args.getString(if (call.name == "set_value") "value" else "text")
                if (!grant.fill || text.isBlank() || text.length > 4096 || privateGuideLabel(text)) return restricted()
                // This editor port inserts at a proven cursor. Never append when a replace was requested.
                if (call.name == "set_value" && target.editor?.digest != phoneTextDigest("")) return restricted()
            }
            else -> return restricted()
        }
        val plainIndexedButton =
            call.name == "click" &&
                step == PhoneStep.Open &&
                item != null &&
                !item.checkable &&
                !item.checked &&
                item.editor == null &&
                target.role == PhoneRole.Button &&
                target.label == item.label &&
                target.bounds == item.bounds &&
                target.steps == item.steps &&
                target.fullLabelDigest == item.fullLabelDigest
        val axButtonRetry = plainIndexedButton && call.mode == "ax" && seen?.mode == "ax" && seen.pixels == null
        val somSeenPixels = if (plainIndexedButton && call.mode == "som" && seen?.mode == "som") seen.pixels else null
        return submit(
            liveFrame,
            target,
            step,
            text,
            allowSameButtonRetry = axButtonRetry,
            somSeenPixels = somSeenPixels,
        )
    }

    private suspend fun scroll(
        frame: PhoneFrame,
        item: PhoneElement?,
        args: JSONObject,
    ): JSONObject {
        val direction = args.optString("direction", "down").lowercase(Locale.ROOT)
        val amount = (args.nativeInteger("amount") ?: 1L).coerceIn(1L, 10L).toInt()
        val step =
            when (direction) {
                "up" -> PhoneStep.Backward
                "down" -> PhoneStep.Forward
                "left" -> PhoneStep.ScrollLeft
                "right" -> PhoneStep.ScrollRight
                else -> return restricted()
            }
        val axTarget =
            if (item != null) {
                val liveIdx = locateTargetElementIndex(item, frame.elements) ?: return stale()
                val matched = frame.elements[liveIdx]
                if (matched.role != item.role) return stale()
                val initialBox = item.box()
                val matchedBox = matched.box()
                if (initialBox == null || matchedBox == null || guideBoxIoU(initialBox, matchedBox) < MIN_ELEMENT_IOU) {
                    return stale()
                }
                if (step !in matched.steps) {
                    return if (step in item.steps) stale() else restricted()
                }
                matched
            } else {
                rankDefaultScrollTargets(frame.elements, step).firstOrNull()
            }
        if (axTarget != null) {
            return executeAxScroll(
                initialFrame = frame,
                initialTarget = axTarget,
                step = step,
                amount = amount,
                isPaused = { paused },
                isLive = ::live,
                isPermitted = { service.permitsControl(this, step, frame.packageName, frame.window) },
                readFrame = { reader.read() },
                submitStep = { f, t -> submit(f, t, step, null) },
                settle = { delay(160L) },
                pausedError = ::pausedError,
                restrictedError = ::restricted,
                acceptedResult = ::accepted,
                nowUptimeMs = SystemClock::uptimeMillis,
                readScrollEvents = service::scrollEventsSince,
            )
        }
        when (decideNoAxScrollFallback(frame, step, homePackages)) {
            NoAxScrollFallback.ReachedEdge -> {
                return computerFailure(
                    "already_at_edge",
                    "Already at scroll edge; no scroll input was sent.",
                ).put("steps_executed", 0).put("reached_edge", true)
            }
            NoAxScrollFallback.NoTarget -> {
                return computerFailure(
                    "no_scroll_target",
                    "No scrollable target is available in this direction on the current screen.",
                ).put("steps_executed", 0)
            }
            NoAxScrollFallback.SwipeGesture -> Unit
        }
        // Fallback to a safe-area swipe gesture only on non-Home screens with no AX scroll containers.
        // Uses viewportSafety() so scrolling works even in ax-only mode (canCapture == false).
        val safety = service.viewportSafety(this) ?: return pausedOr(::restricted)
        val box = safety.visible
        if (!box.valid || box.width < 120 || box.height < 120) return restricted()
        val cx = box.left + box.width / 2
        val cy = box.top + box.height / 2
        val padY = (box.height * 0.22).toInt().coerceAtLeast(24)
        val padX = (box.width * 0.16).toInt().coerceAtLeast(24)
        var (fx, fy, tx, ty) =
            when (direction) {
                "down" -> intArrayOf(cx, box.bottom - padY, cx, box.top + padY)
                "up" -> intArrayOf(cx, box.top + padY, cx, box.bottom - padY)
                "right" -> intArrayOf(box.right - padX, cy, box.left + padX, cy)
                "left" -> intArrayOf(box.left + padX, cy, box.right - padX, cy)
                else -> return restricted()
            }
        var swipeBox = sweepBox(fx, fy, tx, ty, pad = 8)
        if ((direction == "left" || direction == "right") &&
            safety.exemptSystemEdgeBoxes.any { it.intersects(swipeBox) || it.contains(fx, fy) || it.contains(tx, ty) }
        ) {
            var leftBound = minOf(fx, tx)
            var rightBound = maxOf(fx, tx)
            val midX = box.left + box.width / 2
            for (exempt in safety.exemptSystemEdgeBoxes) {
                if (!exempt.intersects(swipeBox) && !exempt.contains(fx, fy) && !exempt.contains(tx, ty)) continue
                if (exempt.left + exempt.width / 2 < midX) {
                    leftBound = maxOf(leftBound, exempt.right + 8)
                } else {
                    rightBound = minOf(rightBound, exempt.left - 8)
                }
            }
            if (rightBound - leftBound < 80) return restricted()
            if (direction == "right") {
                fx = rightBound
                tx = leftBound
            } else {
                fx = leftBound
                tx = rightBound
            }
            swipeBox = sweepBox(fx, fy, tx, ty, pad = 8)
        }
        if (!swipeBox.valid ||
            covered(swipeBox.rect()) ||
            safety.redactedBoxes.any { it.intersects(swipeBox) } ||
            safety.exemptSystemEdgeBoxes.any { it.intersects(swipeBox) }
        ) {
            return restricted()
        }
        val repetitions = amount.coerceAtMost(5)
        var lastOutcome: GestureDispatchOutcome? = null
        val result =
            executeFallbackSwipeScroll(
                initialFrame = frame,
                step = step,
                repetitions = repetitions,
                viewportBox = box,
                clampedFrom = amount.takeIf { it > repetitions },
                isPaused = { paused },
                isLive = ::live,
                isPermitted = { service.permitsControl(this, step, frame.packageName, frame.window) },
                checkSafety = {
                    val liveSafety = service.viewportSafety(this)
                    liveSafety != null &&
                        liveSafety.visible.contains(fx, fy) &&
                        liveSafety.visible.contains(tx, ty) &&
                        !covered(swipeBox.rect()) &&
                        liveSafety.redactedBoxes.none { it.intersects(swipeBox) } &&
                        liveSafety.exemptSystemEdgeBoxes.none { it.intersects(swipeBox) }
                },
                readFrame = { reader.read() },
                dispatchSwipe = {
                    val outcome =
                        dispatchAndAwait(
                            guideSwipeGesture(fx, fy, tx, ty),
                            packageName = frame.packageName,
                            bounds = swipeBox.toTouchYieldBounds(),
                            windowId = frame.window,
                        )
                    lastOutcome = outcome
                    outcome == GestureDispatchOutcome.Completed
                },
                settle = { delay(120L) },
                pausedError = ::pausedError,
                restrictedError = ::restricted,
                unknownError = {
                    singleStepGestureResult(lastOutcome ?: GestureDispatchOutcome.NotDispatched)
                },
                acceptedResult = ::accepted,
                nowUptimeMs = SystemClock::uptimeMillis,
                readScrollEvents = service::scrollEventsSince,
            )
        return finalizeFallbackSwipeResult(
            result = result,
            lastOutcome = lastOutcome,
            paused = paused,
            pausedError = ::pausedError,
            notDispatchedError = ::notDispatched,
            unknownError = ::dispatchedOutcomeUnknown,
            acceptedResult = ::accepted,
        )
    }

    private fun sweepBox(
        fx: Int,
        fy: Int,
        tx: Int,
        ty: Int,
        pad: Int = 8,
    ): GuideVisualBox =
        GuideVisualBox(
            (minOf(fx, tx) - pad).coerceAtLeast(0),
            (minOf(fy, ty) - pad).coerceAtLeast(0),
            maxOf(fx, tx) + pad,
            maxOf(fy, ty) + pad,
        )

    private fun performTrackedGlobalAction(
        action: Int,
        packageName: String,
        windowId: Int? = null,
    ): JSONObject {
        if (paused) return pausedError()
        val token = service.touchYield.beginAction(ScreenActionKind.GlobalAction, packageName, windowId = windowId)
        val ok =
            try {
                beginInput() && service.performGlobalAction(action)
            } catch (error: RuntimeException) {
                service.touchYield.cancelAction(token)
                throw error
            }
        if (ok) service.touchYield.finishAction(token) else service.touchYield.cancelAction(token)
        return if (ok) accepted() else pausedOr(::unknown)
    }

    private fun notDispatched(): JSONObject =
        if (!live() || commandDeadline?.remainingMs() == 0L) {
            restricted().put("input_submitted", false)
        } else {
            computerFailure(
                "gesture_not_dispatched",
                "Android did not accept the gesture; no input was dispatched.",
            ).put("input_submitted", false)
        }

    private fun dispatchedOutcomeUnknown(): JSONObject =
        computerFailure(
            "timeout_outcome_unknown",
            "Gesture was dispatched to Android, but the outcome is unknown or unverified.",
        ).put("input_submitted", true)
            .put("effect", "unverifiable")
            .put("verified", false)

    private fun singleStepGestureResult(outcome: GestureDispatchOutcome): JSONObject =
        resolveSingleStepGestureResult(
            outcome = outcome,
            paused = paused,
            pausedError = ::pausedError,
            notDispatchedError = ::notDispatched,
            unknownError = ::dispatchedOutcomeUnknown,
            acceptedResult = ::accepted,
        )

    private suspend fun dispatchAndAwait(
        gesture: GestureDescription,
        timeoutMs: Long = 1800L,
        packageName: String? = null,
        bounds: TouchYieldBounds? = null,
        outsidePlan: GestureOutsidePlan? = null,
        windowId: Int? = null,
    ): GestureDispatchOutcome {
        if (paused || closed) return GestureDispatchOutcome.NotDispatched
        val plan = outsidePlan ?: gesture.toOutsidePlan()
        val token = service.touchYield.beginAction(ScreenActionKind.Gesture, packageName, bounds, plan, windowId = windowId)
        return dispatchGestureWithOutcome(
            timeoutMs = timeoutMs,
            isPausedOrClosed = { paused || closed },
            beginInput = ::beginInput,
            finishAction = { service.touchYield.finishAction(token) },
            cancelAction = { service.touchYield.cancelAction(token) },
            registerPauseWaiter = { waiter -> synchronized(pauseWaiters) { pauseWaiters.add(waiter) } },
            unregisterPauseWaiter = { waiter -> synchronized(pauseWaiters) { pauseWaiters.remove(waiter) } },
            dispatch = { onCompleted, onCancelled ->
                service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            onCompleted()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            onCancelled()
                        }
                    },
                    null,
                )
            },
            onGestureCancelled = { didSettle ->
                if (shouldForwardGestureCancelled(didSettle, paused, closed)) {
                    service.touchYield.onGestureCancelled()
                }
            },
        )
    }

    private fun isSafeGestureElement(element: PhoneElement): Boolean =
        element.role != PhoneRole.Editor &&
            (PhoneStep.Open in element.steps || PhoneStep.LongClick in element.steps) &&
            mayClickGuideLabel(element.label) &&
            (!element.checkable || !isSensitiveToggleLabel(element.label))

    private fun smallestInteractiveAt(
        elements: List<PhoneElement>,
        px: Int,
        py: Int,
    ): PhoneElement? =
        elements
            .mapNotNull { el ->
                if (el.role != PhoneRole.Button && el.role != PhoneRole.Editor) return@mapNotNull null
                val box = el.box() ?: return@mapNotNull null
                if (box.contains(px, py)) el to box else null
            }.minByOrNull { (_, box) -> box.width.toLong() * box.height.toLong() }
            ?.first

    private fun isDestructiveScreen(
        frame: PhoneFrame,
        pixels: PhonePixels?,
    ): Boolean =
        frame.destructiveDialog ||
            (pixels != null && isDestructiveConfirmationDialog(pixels.lines.asSequence().map { it.label }))

    private suspend fun verifyDestructiveSafe(
        frame: PhoneFrame,
        seenPixels: PhonePixels?,
        targetLabel: String?,
    ): Boolean {
        val sensitiveTarget = targetLabel == null || isGenericAffirmativeButton(targetLabel)
        if (!sensitiveTarget) return true
        if (isDestructiveScreen(frame, seenPixels)) return false
        if (seenPixels == null) return true
        val prevImaging = imaging
        imaging = true
        return try {
            val fresh = picture(frame, 0, false) ?: return false
            val latest = reader.read() ?: return false
            latest.sameWindow(frame) && !isDestructiveScreen(latest, fresh)
        } finally {
            imaging = prevImaging
        }
    }

    private class GestureTarget(
        val px: Int,
        val py: Int,
        val area: GuideVisualBox,
        val label: String,
        val checkable: Boolean,
    )

    private fun hasForbiddenVisualOverlap(
        frame: PhoneFrame,
        pixels: PhonePixels?,
        px: Int,
        py: Int,
        area: GuideVisualBox,
        checkable: Boolean,
    ): Boolean {
        if (frame.elements.any {
                it.role == PhoneRole.Text &&
                    (it.box()?.intersects(area) == true || it.box()?.contains(px, py) == true) &&
                    (containsForbiddenGuideAction(it.label) || (checkable && isSensitiveToggleLabel(it.label)))
            }
        ) {
            return true
        }
        if (pixels != null) {
            val localX = px - pixels.area.left
            val localY = py - pixels.area.top
            val localArea = area.intersection(pixels.area).takeIf { it.valid }?.relativeTo(pixels.area)
            if (pixels.lines.any {
                    (it.bounds.contains(localX, localY) || (localArea != null && it.bounds.intersects(localArea))) &&
                        (containsForbiddenGuideAction(it.label) || (checkable && isSensitiveToggleLabel(it.label)))
                }
            ) {
                return true
            }
        }
        return false
    }

    private enum class PixelCheck {
        Verified,
        Stale,
        Restricted,
    }

    private suspend fun verifyElementGesturePixels(
        frame: PhoneFrame,
        seenPixels: PhonePixels?,
        targets: List<GestureTarget>,
    ): PixelCheck {
        if (seenPixels == null) {
            val safe =
                targets.all { target ->
                    frame.redactedBoxes.none { it.intersects(target.area) || it.contains(target.px, target.py) } &&
                        !hasForbiddenVisualOverlap(frame, null, target.px, target.py, target.area, target.checkable) &&
                        !isBlockedAffirmativePoint(frame, null, target.px, target.py, target.area, target.label)
                }
            return if (safe) PixelCheck.Verified else PixelCheck.Restricted
        }
        if (!live()) return PixelCheck.Restricted
        val prevImaging = imaging
        imaging = true
        return try {
            val verifyBoxes =
                targets.mapNotNull { target ->
                    visibleLocalTargetBox(seenPixels.area, target.area, target.px, target.py)
                }
            val fresh =
                when (val captured = capturePixels(frame, 0, false, encodePng = false, verifyBoxes = verifyBoxes)) {
                    is PixelCapture.Captured -> captured.pixels
                    PixelCapture.Stale -> return PixelCheck.Stale
                    PixelCapture.Restricted -> return PixelCheck.Restricted
                }
            val latest = reader.read() ?: return PixelCheck.Restricted
            if (targets.any { target ->
                    latest.redactedBoxes.any { it.intersects(target.area) || it.contains(target.px, target.py) } ||
                        hasForbiddenVisualOverlap(latest, fresh, target.px, target.py, target.area, target.checkable) ||
                        isBlockedAffirmativePoint(latest, fresh, target.px, target.py, target.area, target.label)
                }
            ) {
                return PixelCheck.Restricted
            }
            if (fresh.area != seenPixels.area || !latest.sameWindow(frame)) return PixelCheck.Stale
            for (target in targets) {
                val localArea =
                    visibleLocalTargetBox(seenPixels.area, target.area, target.px, target.py)
                        ?: return PixelCheck.Stale
                if (!seenPixels.regionMatches(fresh, localArea)) return PixelCheck.Stale
            }
            PixelCheck.Verified
        } finally {
            imaging = prevImaging
        }
    }

    private fun isBlockedAffirmativePoint(
        frame: PhoneFrame,
        pixels: PhonePixels?,
        px: Int,
        py: Int,
        area: GuideVisualBox,
        hitLabel: String? = null,
    ): Boolean {
        if (!isDestructiveScreen(frame, pixels)) return false
        if (hitLabel != null && isGenericAffirmativeButton(hitLabel)) return true
        if (smallestInteractiveAt(frame.elements, px, py)?.let { isGenericAffirmativeButton(it.label) } == true) return true
        if (frame.elements.any {
                it.role == PhoneRole.Text &&
                    (it.box()?.intersects(area) == true || it.box()?.contains(px, py) == true) &&
                    isGenericAffirmativeButton(it.label)
            }
        ) {
            return true
        }
        if (pixels != null) {
            val localX = px - pixels.area.left
            val localY = py - pixels.area.top
            val localArea = area.intersection(pixels.area).takeIf { it.valid }?.relativeTo(pixels.area)
            if (pixels.lines.any {
                    (it.bounds.contains(localX, localY) || (localArea != null && it.bounds.intersects(localArea))) &&
                        isGenericAffirmativeButton(it.label)
                }
            ) {
                return true
            }
        }
        return false
    }

    private class ResolvedPoint(
        val box: GuideVisualBox,
        val label: String?,
        val checkable: Boolean,
    )

    private fun resolvePointInView(
        view: PhoneComputerView,
        px: Int,
        py: Int,
    ): ResolvedPoint? {
        val frame = view.frame
        val pixels = view.pixels ?: return null
        val localX = px - pixels.area.left
        val localY = py - pixels.area.top
        if (pixels.lines.any { it.bounds.contains(localX, localY) && containsForbiddenGuideAction(it.label) }) {
            return null
        }
        val interactiveHit = smallestInteractiveAt(frame.elements, px, py)
        if (interactiveHit != null) {
            if (!isSafeGestureElement(interactiveHit)) return null
            val box = interactiveHit.box() ?: return null
            if (interactiveHit.checkable &&
                pixels.lines.any { it.bounds.contains(localX, localY) && isSensitiveToggleLabel(it.label) }
            ) {
                return null
            }
            if (frame.elements.any {
                    it.role == PhoneRole.Text &&
                        it.box()?.intersects(box) == true &&
                        (
                            containsForbiddenGuideAction(it.label) ||
                                (interactiveHit.checkable && isSensitiveToggleLabel(it.label))
                        )
                }
            ) {
                return null
            }
            val localHitBox = box.intersection(pixels.area).takeIf { it.valid }?.relativeTo(pixels.area)
            if (localHitBox != null &&
                pixels.lines.any {
                    it.bounds.intersects(localHitBox) &&
                        (
                            containsForbiddenGuideAction(it.label) ||
                                (interactiveHit.checkable && isSensitiveToggleLabel(it.label))
                        )
                }
            ) {
                return null
            }
            if (isBlockedAffirmativePoint(frame, pixels, px, py, box, interactiveHit.label)) return null
            return ResolvedPoint(box, interactiveHit.label, interactiveHit.checkable)
        }
        if (pixels.lines.any { it.bounds.contains(localX, localY) && isSensitiveToggleLabel(it.label) }) {
            return null
        }
        if (frame.elements.any {
                it.role == PhoneRole.Text &&
                    it.box()?.contains(px, py) == true &&
                    (containsForbiddenGuideAction(it.label) || isSensitiveToggleLabel(it.label))
            }
        ) {
            return null
        }
        val hit = visualTapTarget(pixels.area, localX, localY, pixels.lines) ?: return null
        val b = hit.bounds
        val hitScreenBox =
            GuideVisualBox(
                b.left + pixels.area.left,
                b.top + pixels.area.top,
                b.right + pixels.area.left,
                b.bottom + pixels.area.top,
            )
        if (isBlockedAffirmativePoint(frame, pixels, px, py, hitScreenBox, hit.label)) return null
        if (frame.elements.any {
                it.role == PhoneRole.Text &&
                    it.box()?.intersects(hitScreenBox) == true &&
                    (containsForbiddenGuideAction(it.label) || isSensitiveToggleLabel(it.label))
            }
        ) {
            return null
        }
        if (pixels.lines.any {
                it !== hit &&
                    it.bounds.intersects(b) &&
                    (containsForbiddenGuideAction(it.label) || isSensitiveToggleLabel(it.label))
            }
        ) {
            return null
        }
        return ResolvedPoint(hitScreenBox, hit.label, checkable = true)
    }

    private class ResolvedGesture(
        val point: Pair<Int, Int>,
        val area: GuideVisualBox,
        val redacted: List<GuideVisualBox>,
        val hitLabel: String?,
        val checkable: Boolean,
        val latest: PhoneFrame,
    )

    private sealed interface GesturePointResolution {
        class Resolved(
            val gesture: ResolvedGesture,
        ) : GesturePointResolution

        class Rejected(
            val reason: ScreenReadRejection,
        ) : GesturePointResolution

        data object Stale : GesturePointResolution

        data object Restricted : GesturePointResolution
    }

    private suspend fun resolveGesturePoint(
        view: PhoneComputerView,
        item: PhoneElement?,
        args: JSONObject,
    ): GesturePointResolution {
        val frame = view.frame
        if (item != null) {
            if (!isSafeGestureElement(item)) return GesturePointResolution.Restricted
            val latest =
                when (val outcome = reader.readWithOutcome()) {
                    is ScreenReadOutcome.Frame -> outcome.frame
                    is ScreenReadOutcome.Rejected -> return GesturePointResolution.Rejected(outcome.reason)
                }
            if (!latest.sameWindow(frame)) return GesturePointResolution.Stale
            val idx = locateTargetElementIndex(item, latest.elements) ?: return GesturePointResolution.Stale
            val matched = latest.elements[idx]
            if (!isSafeGestureElement(matched)) return GesturePointResolution.Restricted
            val box = matched.box() ?: return GesturePointResolution.Stale
            val px = box.left + box.width / 2
            val py = box.top + box.height / 2
            val gesture = ResolvedGesture(px to py, box, latest.redactedBoxes, matched.label, matched.checkable, latest)
            return GesturePointResolution.Resolved(gesture)
        }
        val pixels = view.pixels ?: return GesturePointResolution.Stale
        val x =
            args.nativeInteger("x")?.takeIf { it in 0L until pixels.width.toLong() }?.toInt()
                ?: return GesturePointResolution.Stale
        val y =
            args.nativeInteger("y")?.takeIf { it in 0L until pixels.height.toLong() }?.toInt()
                ?: return GesturePointResolution.Stale
        val (px, py) = pixels.fromImage(x, y) ?: return GesturePointResolution.Stale
        val resolved = resolvePointInView(view, px, py) ?: return GesturePointResolution.Stale
        val gesture =
            ResolvedGesture(
                px to py,
                resolved.box,
                frame.redactedBoxes,
                resolved.label,
                resolved.checkable,
                frame,
            )
        return GesturePointResolution.Resolved(gesture)
    }

    private suspend fun longClick(
        view: PhoneComputerView,
        item: PhoneElement?,
        args: JSONObject,
        liveFrame: PhoneFrame,
    ): JSONObject {
        val frame = view.frame
        if (item != null && PhoneStep.LongClick in item.steps) {
            val liveIdx = locateTargetElementIndex(item, liveFrame.elements) ?: return stale()
            val liveMatched = liveFrame.elements[liveIdx]
            if (liveMatched.role != item.role || PhoneStep.LongClick !in liveMatched.steps) return stale()
            val box = liveMatched.box() ?: return stale()
            val px = box.left + box.width / 2
            val py = box.top + box.height / 2
            if (hasForbiddenVisualOverlap(liveFrame, view.pixels, px, py, box, liveMatched.checkable)) {
                return restricted()
            }
            when (
                verifyElementGesturePixels(
                    liveFrame,
                    view.pixels,
                    listOf(GestureTarget(px, py, box, liveMatched.label, liveMatched.checkable)),
                )
            ) {
                PixelCheck.Verified -> Unit
                PixelCheck.Stale -> return resolvePixelCaptureFailure(paused, true, ::pausedError, ::stale, ::restricted)
                PixelCheck.Restricted -> return resolvePixelCaptureFailure(paused, false, ::pausedError, ::stale, ::restricted)
            }
            return submit(liveFrame, liveMatched, PhoneStep.LongClick, null)
        }
        if (item != null && !isSafeGestureElement(item)) return restricted()
        val resolved =
            when (val resolution = resolveGesturePoint(view, item, args)) {
                is GesturePointResolution.Resolved -> resolution.gesture
                is GesturePointResolution.Rejected -> return secondaryReadFailure(resolution.reason)
                GesturePointResolution.Restricted -> return pausedOr(::restricted)
                GesturePointResolution.Stale -> return pausedOr(::stale)
            }
        val (px, py) = resolved.point
        val area = resolved.area
        val areaRect = area.rect()
        if (covered(areaRect) || resolved.redacted.any { it.intersects(area) || it.contains(px, py) }) {
            return restricted()
        }
        if (item == null) {
            val pixels = view.pixels ?: return stale()
            if (!canCapture) return restricted()
            val localArea = visibleLocalTargetBox(pixels.area, area, px, py) ?: return stale()
            val fresh = picture(liveFrame, 0, false) ?: return pausedOr(::stale)
            if (fresh.area != pixels.area || !pixels.regionMatches(fresh, localArea)) return stale()
            val latest =
                when (val outcome = reader.readWithOutcome()) {
                    is ScreenReadOutcome.Frame -> outcome.frame
                    is ScreenReadOutcome.Rejected -> return secondaryReadFailure(outcome.reason)
                }
            if (!latest.sameWindow(liveFrame) ||
                latest.redactedBoxes.any { it.intersects(area) || it.contains(px, py) } ||
                hasForbiddenVisualOverlap(latest, fresh, px, py, area, resolved.checkable) ||
                isBlockedAffirmativePoint(latest, fresh, px, py, area, resolved.hitLabel)
            ) {
                return restricted()
            }
        } else {
            when (
                verifyElementGesturePixels(
                    resolved.latest,
                    view.pixels,
                    listOf(GestureTarget(px, py, area, resolved.hitLabel.orEmpty(), resolved.checkable)),
                )
            ) {
                PixelCheck.Verified -> Unit
                PixelCheck.Stale -> return resolvePixelCaptureFailure(paused, true, ::pausedError, ::stale, ::restricted)
                PixelCheck.Restricted -> return resolvePixelCaptureFailure(paused, false, ::pausedError, ::stale, ::restricted)
            }
        }
        if (service.visualEvidence(this, area, px to py) == null ||
            !service.permitsControl(this, PhoneStep.Open, liveFrame.packageName, liveFrame.window) ||
            !live() ||
            covered(areaRect)
        ) {
            return pausedOr(::stale)
        }
        currentCoroutineContext().ensureActive()
        val outcome =
            dispatchAndAwait(
                guideLongPressGesture(px, py, 650L),
                timeoutMs = 1500L,
                packageName = liveFrame.packageName,
                bounds = area.toTouchYieldBounds(),
                windowId = liveFrame.window,
            )
        return singleStepGestureResult(outcome)
    }

    private suspend fun doubleClick(
        view: PhoneComputerView,
        item: PhoneElement?,
        args: JSONObject,
        liveFrame: PhoneFrame,
    ): JSONObject {
        val frame = view.frame
        if (item != null && !isSafeGestureElement(item)) return restricted()
        val resolved =
            when (val resolution = resolveGesturePoint(view, item, args)) {
                is GesturePointResolution.Resolved -> resolution.gesture
                is GesturePointResolution.Rejected -> return secondaryReadFailure(resolution.reason)
                GesturePointResolution.Restricted -> return pausedOr(::restricted)
                GesturePointResolution.Stale -> return pausedOr(::stale)
            }
        val (px, py) = resolved.point
        val area = resolved.area
        val areaRect = area.rect()
        if (covered(areaRect) || resolved.redacted.any { it.intersects(area) || it.contains(px, py) }) {
            return restricted()
        }
        if (item == null) {
            val pixels = view.pixels ?: return stale()
            if (!canCapture) return restricted()
            val localArea = visibleLocalTargetBox(pixels.area, area, px, py) ?: return stale()
            val fresh = picture(liveFrame, 0, false) ?: return pausedOr(::stale)
            if (fresh.area != pixels.area || !pixels.regionMatches(fresh, localArea)) return stale()
            val latest =
                when (val outcome = reader.readWithOutcome()) {
                    is ScreenReadOutcome.Frame -> outcome.frame
                    is ScreenReadOutcome.Rejected -> return secondaryReadFailure(outcome.reason)
                }
            if (!latest.sameWindow(liveFrame) ||
                latest.redactedBoxes.any { it.intersects(area) || it.contains(px, py) } ||
                hasForbiddenVisualOverlap(latest, fresh, px, py, area, resolved.checkable) ||
                isBlockedAffirmativePoint(latest, fresh, px, py, area, resolved.hitLabel)
            ) {
                return restricted()
            }
        } else {
            when (
                verifyElementGesturePixels(
                    resolved.latest,
                    view.pixels,
                    listOf(GestureTarget(px, py, area, resolved.hitLabel.orEmpty(), resolved.checkable)),
                )
            ) {
                PixelCheck.Verified -> Unit
                PixelCheck.Stale -> return resolvePixelCaptureFailure(paused, true, ::pausedError, ::stale, ::restricted)
                PixelCheck.Restricted -> return resolvePixelCaptureFailure(paused, false, ::pausedError, ::stale, ::restricted)
            }
        }
        if (service.visualEvidence(this, area, px to py) == null ||
            !service.permitsControl(this, PhoneStep.Open, liveFrame.packageName, liveFrame.window) ||
            !live() ||
            covered(areaRect)
        ) {
            return pausedOr(::stale)
        }
        currentCoroutineContext().ensureActive()
        val outcome =
            dispatchAndAwait(
                guideDoubleTapGesture(px, py),
                timeoutMs = 1200L,
                packageName = liveFrame.packageName,
                bounds = area.toTouchYieldBounds(),
                windowId = liveFrame.window,
            )
        return singleStepGestureResult(outcome)
    }

    private suspend fun drag(
        view: PhoneComputerView,
        args: JSONObject,
        liveFrame: PhoneFrame,
    ): JSONObject {
        val frame = liveFrame
        val fromPoint: Pair<Int, Int>
        val toPoint: Pair<Int, Int>
        val fromArea: GuideVisualBox
        val toArea: GuideVisualBox
        val latestRedacted: List<GuideVisualBox>
        val usedCoords: Boolean
        if (args.hasDragElements()) {
            val (fromItem, toItem) = view.locateDrag(args) ?: return stale()
            if (!isSafeGestureElement(fromItem) || !isSafeGestureElement(toItem)) return restricted()
            val latest =
                when (val outcome = reader.readWithOutcome()) {
                    is ScreenReadOutcome.Frame -> outcome.frame
                    is ScreenReadOutcome.Rejected -> return secondaryReadFailure(outcome.reason)
                }
            if (!latest.sameWindow(frame)) return stale()
            val freshFromIdx = locateTargetElementIndex(fromItem, latest.elements) ?: return stale()
            val freshToIdx = locateTargetElementIndex(toItem, latest.elements) ?: return stale()
            val freshFrom = latest.elements[freshFromIdx]
            val freshTo = latest.elements[freshToIdx]
            if (!isSafeGestureElement(freshFrom) || !isSafeGestureElement(freshTo)) return restricted()
            fromArea = freshFrom.box() ?: return stale()
            toArea = freshTo.box() ?: return stale()
            fromPoint = (fromArea.left + fromArea.width / 2) to (fromArea.top + fromArea.height / 2)
            toPoint = (toArea.left + toArea.width / 2) to (toArea.top + toArea.height / 2)
            val dragTargets =
                listOf(
                    GestureTarget(fromPoint.first, fromPoint.second, fromArea, freshFrom.label, freshFrom.checkable),
                    GestureTarget(toPoint.first, toPoint.second, toArea, freshTo.label, freshTo.checkable),
                )
            when (verifyElementGesturePixels(latest, view.pixels, dragTargets)) {
                PixelCheck.Verified -> Unit
                PixelCheck.Stale -> return resolvePixelCaptureFailure(paused, true, ::pausedError, ::stale, ::restricted)
                PixelCheck.Restricted -> return resolvePixelCaptureFailure(paused, false, ::pausedError, ::stale, ::restricted)
            }
            latestRedacted = latest.redactedBoxes
            usedCoords = false
        } else {
            val pixels = view.pixels ?: return stale()
            if (!canCapture) return restricted()
            val fx = args.nativeInteger("from_x")?.takeIf { it in 0L until pixels.width.toLong() }?.toInt() ?: return stale()
            val fy = args.nativeInteger("from_y")?.takeIf { it in 0L until pixels.height.toLong() }?.toInt() ?: return stale()
            val tx = args.nativeInteger("to_x")?.takeIf { it in 0L until pixels.width.toLong() }?.toInt() ?: return stale()
            val ty = args.nativeInteger("to_y")?.takeIf { it in 0L until pixels.height.toLong() }?.toInt() ?: return stale()
            fromPoint = pixels.fromImage(fx, fy) ?: return stale()
            toPoint = pixels.fromImage(tx, ty) ?: return stale()
            val resolvedFrom = resolvePointInView(view, fromPoint.first, fromPoint.second) ?: return restricted()
            val resolvedTo = resolvePointInView(view, toPoint.first, toPoint.second) ?: return restricted()
            val fromLocal =
                visibleLocalTargetBox(pixels.area, resolvedFrom.box, fromPoint.first, fromPoint.second)
                    ?: return stale()
            val toLocal =
                visibleLocalTargetBox(pixels.area, resolvedTo.box, toPoint.first, toPoint.second)
                    ?: return stale()
            val fresh = picture(frame, 0, false) ?: return pausedOr(::stale)
            if (fresh.area != pixels.area ||
                !pixels.regionMatches(fresh, fromLocal) ||
                !pixels.regionMatches(fresh, toLocal)
            ) {
                return stale()
            }
            val latest =
                when (val outcome = reader.readWithOutcome()) {
                    is ScreenReadOutcome.Frame -> outcome.frame
                    is ScreenReadOutcome.Rejected -> return secondaryReadFailure(outcome.reason)
                }
            if (!latest.sameWindow(frame)) return stale()
            if (hasForbiddenVisualOverlap(
                    latest,
                    fresh,
                    fromPoint.first,
                    fromPoint.second,
                    resolvedFrom.box,
                    resolvedFrom.checkable,
                ) ||
                hasForbiddenVisualOverlap(
                    latest,
                    fresh,
                    toPoint.first,
                    toPoint.second,
                    resolvedTo.box,
                    resolvedTo.checkable,
                ) ||
                isBlockedAffirmativePoint(latest, fresh, fromPoint.first, fromPoint.second, resolvedFrom.box, resolvedFrom.label) ||
                isBlockedAffirmativePoint(latest, fresh, toPoint.first, toPoint.second, resolvedTo.box, resolvedTo.label)
            ) {
                return restricted()
            }
            fromArea = resolvedFrom.box
            toArea = resolvedTo.box
            latestRedacted = latest.redactedBoxes
            usedCoords = true
        }
        val (fx, fy) = fromPoint
        val (tx, ty) = toPoint
        val dragSweep = sweepBox(fx, fy, tx, ty, pad = 8)
        if (covered(fromArea.rect()) || covered(toArea.rect()) || covered(dragSweep.rect())) return restricted()
        if (latestRedacted.any { it.intersects(fromArea) || it.intersects(toArea) || it.intersects(dragSweep) }) {
            return restricted()
        }
        val fromEv = service.visualEvidence(this, fromArea, fx to fy)
        val toEv = service.visualEvidence(this, toArea, tx to ty)
        if (fromEv == null ||
            toEv == null ||
            !fromEv.sameWindowAndSecurity(toEv) ||
            toEv.redactedBoxes.any { it.intersects(dragSweep) }
        ) {
            return resolvePixelCaptureFailure(paused, usedCoords, ::pausedError, ::stale, ::restricted)
        }
        if (!service.permitsControl(this, PhoneStep.Open, frame.packageName, frame.window) ||
            !live() ||
            covered(fromArea.rect()) ||
            covered(toArea.rect()) ||
            covered(dragSweep.rect())
        ) {
            return pausedOr(::stale)
        }
        currentCoroutineContext().ensureActive()
        val dragBounds = dragSweep.toTouchYieldBounds()
        val (holdGesture, holdStroke) = guideDragStartGesture(fx, fy)
        val holdOutcome =
            dispatchAndAwait(
                holdGesture,
                timeoutMs = 1200L,
                packageName = frame.packageName,
                bounds = dragBounds,
                outsidePlan = holdGesture.toOutsidePlan(),
                windowId = frame.window,
            )
        if (holdOutcome != GestureDispatchOutcome.Completed) return singleStepGestureResult(holdOutcome)
        postHoldDragOutcome(
            paused = paused,
            closed = closed,
            live = live(),
            coroutineActive = currentCoroutineContext().isActive,
        )?.let { return singleStepGestureResult(it) }
        val moveGesture = guideDragContinueGesture(holdStroke, fx, fy, tx, ty)
        val moveOutcome =
            dispatchAndAwait(
                moveGesture,
                timeoutMs = 2000L,
                packageName = frame.packageName,
                bounds = dragBounds,
                outsidePlan = GestureOutsidePlan(expectedDownCount = 0, maxDownStartDelayMs = 0L),
                windowId = frame.window,
            )
        val effectiveMoveOutcome =
            if (moveOutcome == GestureDispatchOutcome.NotDispatched) {
                GestureDispatchOutcome.DispatchedOutcomeUnknown
            } else {
                moveOutcome
            }
        return singleStepGestureResult(effectiveMoveOutcome)
    }

    private fun applyTracked(
        frame: PhoneFrame,
        target: PhoneElement,
        step: PhoneStep,
        text: String?,
        allowSameButtonRetry: Boolean,
        allowSomReverify: Boolean,
    ): PhoneSubmission {
        val token =
            service.touchYield.beginAction(
                step.toScreenActionKind(),
                frame.packageName,
                target.box()?.toTouchYieldBounds(),
                windowId = frame.window,
            )
        val outcome =
            try {
                reader.apply(
                    frame,
                    target,
                    step,
                    text,
                    allowSameFrameRetry = false,
                    allowSameButtonRetry = allowSameButtonRetry,
                    allowSomReverify = allowSomReverify,
                )
            } catch (error: RuntimeException) {
                service.touchYield.cancelAction(token)
                throw error
            }
        when (outcome) {
            PhoneSubmission.Accepted, PhoneSubmission.Unconfirmed -> service.touchYield.finishAction(token)
            PhoneSubmission.Stale, PhoneSubmission.NeedsReverify -> service.touchYield.cancelAction(token)
        }
        return outcome
    }

    private suspend fun submit(
        frame: PhoneFrame,
        target: PhoneElement,
        step: PhoneStep,
        text: String?,
        allowSameButtonRetry: Boolean = false,
        somSeenPixels: PhonePixels? = null,
    ): JSONObject {
        if (paused) return pausedError()
        if (!live() || step !in target.steps) return pausedOr(::restricted)
        return when (
            applyTracked(
                frame,
                target,
                step,
                text,
                allowSameButtonRetry = allowSameButtonRetry,
                allowSomReverify = somSeenPixels != null,
            )
        ) {
            PhoneSubmission.Stale -> pausedOr(::stale)
            PhoneSubmission.Unconfirmed -> pausedOr(::unknown)
            PhoneSubmission.Accepted -> accepted()
            PhoneSubmission.NeedsReverify -> {
                if (paused) return pausedError()
                val pixels = somSeenPixels ?: return stale()
                val freshFrame =
                    when (val outcome = reader.readWithOutcome()) {
                        is ScreenReadOutcome.Frame -> outcome.frame
                        is ScreenReadOutcome.Rejected -> return secondaryReadFailure(outcome.reason)
                    }
                if (!freshFrame.sameWindow(frame)) return stale()
                val freshIdx = locateTargetElementIndex(target, freshFrame.elements) ?: return stale()
                val freshTarget = freshFrame.elements[freshIdx]
                val somGuard = GuideTargetRead(frame, target, step, false, allowSameButtonRetry = true)
                if (!somGuard.canReacquireForSom(freshFrame) || step !in freshTarget.steps) {
                    return stale()
                }
                val box = freshTarget.box() ?: return stale()
                val px = box.left + box.width / 2
                val py = box.top + box.height / 2
                if (hasForbiddenVisualOverlap(freshFrame, pixels, px, py, box, checkable = false)) {
                    return restricted()
                }
                when (
                    verifyElementGesturePixels(
                        freshFrame,
                        pixels,
                        listOf(GestureTarget(px, py, box, freshTarget.label, checkable = false)),
                    )
                ) {
                    PixelCheck.Verified -> Unit
                    PixelCheck.Stale -> return pausedOr(::stale)
                    PixelCheck.Restricted -> return pausedOr(::restricted)
                }
                if (paused) return pausedError()
                if (!live() || step !in freshTarget.steps) return pausedOr(::restricted)
                when (
                    applyTracked(
                        freshFrame,
                        freshTarget,
                        step,
                        text,
                        allowSameButtonRetry = false,
                        allowSomReverify = false,
                    )
                ) {
                    PhoneSubmission.Accepted -> accepted()
                    PhoneSubmission.Unconfirmed -> pausedOr(::unknown)
                    PhoneSubmission.Stale, PhoneSubmission.NeedsReverify -> pausedOr(::stale)
                }
            }
        }
    }

    private suspend fun clickAt(
        view: PhoneComputerView,
        args: JSONObject,
        liveFrame: PhoneFrame,
    ): JSONObject {
        val pixels = view.pixels ?: return stale()
        val x = args.nativeInteger("x")?.takeIf { it in 0L until pixels.width.toLong() }?.toInt() ?: return stale()
        val y = args.nativeInteger("y")?.takeIf { it in 0L until pixels.height.toLong() }?.toInt() ?: return stale()
        val (px, py) = pixels.fromImage(x, y) ?: return stale()
        val localX = px - pixels.area.left
        val localY = py - pixels.area.top
        if (pixels.lines.any { it.bounds.contains(localX, localY) && containsForbiddenGuideAction(it.label) }) {
            return restricted()
        }
        val frame = liveFrame
        // Prefer the smallest visible interactive hit (including forbidden children/editors) so we
        // never fall through to an outer clickable wrapper.
        val interactiveHit = smallestInteractiveAt(frame.elements, px, py)
        if (interactiveHit != null) {
            if (!isSafeGestureElement(interactiveHit) || PhoneStep.Open !in interactiveHit.steps) {
                return restricted()
            }
            val box = interactiveHit.box() ?: return restricted()
            if (hasForbiddenVisualOverlap(frame, pixels, px, py, box, interactiveHit.checkable) ||
                isBlockedAffirmativePoint(frame, pixels, px, py, box, interactiveHit.label)
            ) {
                return restricted()
            }
            when (
                verifyElementGesturePixels(
                    frame,
                    pixels,
                    listOf(GestureTarget(px, py, box, interactiveHit.label, interactiveHit.checkable)),
                )
            ) {
                PixelCheck.Verified -> Unit
                PixelCheck.Stale -> return resolvePixelCaptureFailure(paused, true, ::pausedError, ::stale, ::restricted)
                PixelCheck.Restricted -> return resolvePixelCaptureFailure(paused, false, ::pausedError, ::stale, ::restricted)
            }
            return submit(frame, interactiveHit, PhoneStep.Open, null)
        }
        if (pixels.lines.any { it.bounds.contains(localX, localY) && isSensitiveToggleLabel(it.label) }) {
            return restricted()
        }
        if (frame.elements.any {
                it.role == PhoneRole.Text &&
                    it.box()?.contains(px, py) == true &&
                    (containsForbiddenGuideAction(it.label) || isSensitiveToggleLabel(it.label))
            }
        ) {
            return restricted()
        }
        if (!canCapture) return restricted()
        val hit = visualTapTarget(pixels.area, localX, localY, pixels.lines) ?: return restricted()
        val localArea = hit.bounds
        val area = localArea.rect().apply { offset(pixels.area.left, pixels.area.top) }
        val areaBox = area.visualBox()
        if (isBlockedAffirmativePoint(frame, pixels, px, py, areaBox, hit.label)) return restricted()
        if (frame.elements.any {
                it.role == PhoneRole.Text &&
                    it.box()?.intersects(areaBox) == true &&
                    (containsForbiddenGuideAction(it.label) || isSensitiveToggleLabel(it.label))
            }
        ) {
            return restricted()
        }
        if (pixels.lines.any {
                it !== hit &&
                    it.bounds.intersects(localArea) &&
                    (containsForbiddenGuideAction(it.label) || isSensitiveToggleLabel(it.label))
            }
        ) {
            return restricted()
        }
        if (covered(area)) return restricted()
        val fresh = picture(frame, 0, false) ?: return pausedOr(::stale)
        val latest =
            when (val outcome = reader.readWithOutcome()) {
                is ScreenReadOutcome.Frame -> outcome.frame
                is ScreenReadOutcome.Rejected -> return secondaryReadFailure(outcome.reason)
            }
        if (!latest.sameWindow(frame) ||
            fresh.area != pixels.area ||
            !pixels.regionMatches(fresh, localArea)
        ) {
            return stale()
        }
        if (hasForbiddenVisualOverlap(latest, fresh, px, py, areaBox, checkable = true) ||
            isBlockedAffirmativePoint(latest, fresh, px, py, areaBox, hit.label)
        ) {
            return restricted()
        }
        if (service.visualEvidence(this, areaBox, px to py) == null ||
            !service.permitsControl(this, PhoneStep.Open, frame.packageName, frame.window) ||
            !live() ||
            covered(area)
        ) {
            return pausedOr(::stale)
        }
        currentCoroutineContext().ensureActive()
        val outcome =
            dispatchAndAwait(
                guideTapGesture(px, py),
                timeoutMs = 1200L,
                packageName = frame.packageName,
                bounds = areaBox.toTouchYieldBounds(),
                windowId = frame.window,
            )
        return singleStepGestureResult(outcome)
    }
}

internal enum class GestureDispatchOutcome {
    Completed,
    NotDispatched,
    DispatchedOutcomeUnknown,
}

internal suspend fun dispatchGestureWithOutcome(
    timeoutMs: Long,
    isPausedOrClosed: () -> Boolean,
    beginInput: () -> Boolean,
    finishAction: () -> Unit = {},
    cancelAction: () -> Unit = {},
    registerPauseWaiter: (waiter: () -> Unit) -> Unit,
    unregisterPauseWaiter: (waiter: () -> Unit) -> Unit,
    dispatch: (
        onCompleted: () -> Unit,
        onCancelled: () -> Unit,
    ) -> Boolean,
    onGestureCancelled: (didSettle: Boolean) -> Unit = {},
): GestureDispatchOutcome {
    if (isPausedOrClosed()) return GestureDispatchOutcome.NotDispatched
    val settled = AtomicBoolean(false)
    val dispatchAttempted = AtomicBoolean(false)
    val dispatchRejected = AtomicBoolean(false)
    val dispatched = AtomicBoolean(false)
    val callbackInvoked = AtomicBoolean(false)
    var registeredWaiter: (() -> Unit)? = null

    fun settle(cancelled: Boolean): Boolean {
        if (!settled.compareAndSet(false, true)) return false
        if (cancelled) cancelAction() else finishAction()
        return true
    }

    fun outcomeOnAbort(): GestureDispatchOutcome =
        if (dispatched.get() || callbackInvoked.get() || (dispatchAttempted.get() && !dispatchRejected.get())) {
            GestureDispatchOutcome.DispatchedOutcomeUnknown
        } else {
            GestureDispatchOutcome.NotDispatched
        }

    return try {
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val contResumed = AtomicBoolean(false)

                fun tryResume(value: GestureDispatchOutcome) {
                    if (contResumed.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(value)
                    }
                }

                val waiter: () -> Unit = {
                    settle(cancelled = true)
                    tryResume(outcomeOnAbort())
                }
                registeredWaiter = waiter
                registerPauseWaiter(waiter)
                cont.invokeOnCancellation {
                    unregisterPauseWaiter(waiter)
                    settle(cancelled = true)
                }
                if (isPausedOrClosed() || !beginInput()) {
                    unregisterPauseWaiter(waiter)
                    waiter()
                    return@suspendCancellableCoroutine
                }
                dispatchAttempted.set(true)
                if (isPausedOrClosed() || settled.get()) {
                    dispatchRejected.set(true)
                    unregisterPauseWaiter(waiter)
                    settle(cancelled = true)
                    tryResume(GestureDispatchOutcome.NotDispatched)
                    return@suspendCancellableCoroutine
                }
                val ok =
                    dispatch(
                        {
                            callbackInvoked.set(true)
                            if (isPausedOrClosed()) {
                                settle(cancelled = true)
                                tryResume(GestureDispatchOutcome.DispatchedOutcomeUnknown)
                                return@dispatch
                            }
                            val didSettle = settle(cancelled = false)
                            tryResume(
                                if (didSettle && !isPausedOrClosed()) {
                                    GestureDispatchOutcome.Completed
                                } else {
                                    GestureDispatchOutcome.DispatchedOutcomeUnknown
                                },
                            )
                        },
                        {
                            callbackInvoked.set(true)
                            val didSettle = settle(cancelled = true)
                            onGestureCancelled(didSettle)
                            tryResume(GestureDispatchOutcome.DispatchedOutcomeUnknown)
                        },
                    )
                if (!ok) {
                    if (!callbackInvoked.get()) {
                        dispatchRejected.set(true)
                        settle(cancelled = true)
                        tryResume(GestureDispatchOutcome.NotDispatched)
                    } else {
                        settle(cancelled = true)
                        tryResume(GestureDispatchOutcome.DispatchedOutcomeUnknown)
                    }
                } else {
                    dispatched.set(true)
                    if (isPausedOrClosed()) {
                        settle(cancelled = true)
                        tryResume(GestureDispatchOutcome.DispatchedOutcomeUnknown)
                    }
                }
            }
        } ?: outcomeOnAbort()
    } finally {
        registeredWaiter?.let(unregisterPauseWaiter)
        settle(cancelled = true)
    }
}

internal fun ensureUncertainGestureMetadata(result: JSONObject): JSONObject =
    result.apply {
        put("input_submitted", true)
        put("effect", "unverifiable")
        put("verified", false)
        if (optString("code") == "paused_by_user") {
            put("input_code", "timeout_outcome_unknown")
        }
    }

internal fun finalizeFallbackSwipeResult(
    result: JSONObject,
    lastOutcome: GestureDispatchOutcome?,
    paused: Boolean,
    pausedError: () -> JSONObject,
    notDispatchedError: () -> JSONObject,
    unknownError: () -> JSONObject,
    acceptedResult: () -> JSONObject,
): JSONObject =
    when {
        lastOutcome == GestureDispatchOutcome.DispatchedOutcomeUnknown ->
            ensureUncertainGestureMetadata(result)
        lastOutcome == GestureDispatchOutcome.NotDispatched && result.optInt("steps_executed", 0) == 0 ->
            resolveSingleStepGestureResult(
                outcome = GestureDispatchOutcome.NotDispatched,
                paused = paused || result.optString("code") == "paused_by_user",
                pausedError = {
                    if (result.optString("code") == "paused_by_user") result else pausedError()
                },
                notDispatchedError = {
                    if (result.optString("code") == "gesture_not_dispatched" ||
                        result.optString("code") == "not_allowed"
                    ) {
                        result
                    } else {
                        notDispatchedError()
                    }
                },
                unknownError = unknownError,
                acceptedResult = acceptedResult,
            )
        else -> result
    }

internal fun postHoldDragOutcome(
    paused: Boolean,
    closed: Boolean,
    live: Boolean,
    coroutineActive: Boolean,
): GestureDispatchOutcome? =
    if (paused || closed || !live || !coroutineActive) {
        GestureDispatchOutcome.DispatchedOutcomeUnknown
    } else {
        null
    }

internal fun resolveSingleStepGestureResult(
    outcome: GestureDispatchOutcome,
    paused: Boolean,
    pausedError: () -> JSONObject,
    notDispatchedError: () -> JSONObject,
    unknownError: () -> JSONObject,
    acceptedResult: () -> JSONObject,
): JSONObject =
    when (outcome) {
        GestureDispatchOutcome.Completed -> acceptedResult()
        GestureDispatchOutcome.NotDispatched ->
            if (paused) {
                pausedError().put("input_submitted", false)
            } else {
                notDispatchedError().put("input_submitted", false)
            }
        GestureDispatchOutcome.DispatchedOutcomeUnknown ->
            if (paused) {
                ensureUncertainGestureMetadata(pausedError())
            } else {
                ensureUncertainGestureMetadata(unknownError())
            }
    }
