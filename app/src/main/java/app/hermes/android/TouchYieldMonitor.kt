package app.hermes.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.StringRes
import org.json.JSONObject

internal enum class GuidePauseReason(
    val wireName: String,
    val label: String,
    @param:StringRes val labelResId: Int,
) {
    Manual("manual", "已手动暂停", R.string.parity_phone_control_pause_reason_manual),
    UserTouch("user_touch", "检测到你的触碰", R.string.parity_phone_control_pause_reason_user_touch),
    UserInteraction("user_interaction", "检测到页面操作", R.string.parity_phone_control_pause_reason_user_interaction),
    GestureCancelled("gesture_cancelled", "手势已被打断", R.string.parity_phone_control_pause_reason_gesture_cancelled),
    ;

    fun localizedLabel(
        context: Context,
        locale: HermesLocale,
    ): String = context.forHermesLocale(locale).resources.getString(labelResId)
}

internal enum class ScreenActionKind(
    val semanticEchoWindowMs: Long,
    val outsideTouchEchoWindowMs: Long = 0L,
) {
    Click(semanticEchoWindowMs = 450L),
    LongClick(semanticEchoWindowMs = 450L),
    Scroll(semanticEchoWindowMs = 650L),
    TextInput(semanticEchoWindowMs = 400L),
    Focus(semanticEchoWindowMs = 0L),
    Gesture(semanticEchoWindowMs = 550L, outsideTouchEchoWindowMs = 150L),
    GlobalAction(semanticEchoWindowMs = 350L),
    AppLaunch(semanticEchoWindowMs = 0L),
}

internal data class ScreenActionSnapshot(
    val kind: ScreenActionKind,
    val packageName: String?,
    val updatedAtMs: Long,
    val bounds: TouchYieldBounds? = null,
    val windowId: Int? = null,
)

internal fun classifyTouchYieldPackageOrigin(
    pkg: String?,
    selfPkg: String,
    targetPkg: String?,
    systemUiPackages: Set<String> = emptySet(),
    imePackage: String? = null,
): String =
    when {
        pkg.isNullOrBlank() -> "none"
        pkg == selfPkg -> "self"
        pkg == "com.android.systemui" || pkg in systemUiPackages -> "system_ui"
        !imePackage.isNullOrBlank() && pkg == imePackage -> "ime"
        !targetPkg.isNullOrBlank() && pkg == targetPkg -> "target"
        else -> "other"
    }

internal fun classifyTouchYieldPackageRelation(
    pkg: String?,
    eventPkg: String?,
): String =
    when {
        pkg.isNullOrBlank() -> "none"
        eventPkg.isNullOrBlank() -> "unknown"
        pkg == eventPkg -> "same_as_event"
        else -> "different_from_event"
    }

internal fun classifyTouchYieldScrollAxis(
    interactionKind: SemanticInteractionKind,
    scrollDeltaX: Int,
    scrollDeltaY: Int,
): String =
    when {
        interactionKind != SemanticInteractionKind.Scroll -> "none"
        scrollDeltaX != 0 && scrollDeltaY != 0 -> "both"
        scrollDeltaX != 0 -> "horizontal"
        scrollDeltaY != 0 -> "vertical"
        else -> "unknown"
    }

internal fun classifyTouchYieldRegionRelation(
    eventBounds: TouchYieldBounds?,
    lastActionBounds: TouchYieldBounds?,
): String {
    val event = eventBounds?.takeIf(TouchYieldBounds::valid) ?: return "missing"
    val last = lastActionBounds?.takeIf(TouchYieldBounds::valid) ?: return "missing"
    return if (event.intersects(last)) "intersects" else "disjoint"
}

internal fun classifyTouchYieldWindowRelation(
    eventWindowId: Int?,
    lastActionWindowId: Int?,
): String =
    when {
        eventWindowId == null || eventWindowId < 0 || lastActionWindowId == null || lastActionWindowId < 0 -> "unknown"
        eventWindowId == lastActionWindowId -> "same"
        else -> "different"
    }

internal data class TouchYieldPauseDiagnostic(
    val reason: String,
    val interactionKind: String,
    val eventType: Int,
    val eventOrigin: String,
    val hasBounds: Boolean,
    val sentinelAttached: Boolean,
    val ledgerActiveCount: Int,
    val msSinceWindowChange: Long?,
    val windowChangeOrigin: String,
    val windowChangeRelation: String,
    val msSinceResume: Long?,
    val msSinceSelfInteraction: Long?,
    val msSinceLastAction: Long?,
    val lastActionKind: String?,
    val lastActionOrigin: String,
    val lastActionRelation: String,
    val scrollAxis: String = "none",
    val lastActionRegionRelation: String = "missing",
    val sameWindowAsLastAction: String = "unknown",
) {
    fun toLogJson(): String =
        JSONObject()
            .put("reason", reason)
            .put("interactionKind", interactionKind)
            .put("eventType", eventType)
            .put("eventOrigin", eventOrigin)
            .put("hasBounds", hasBounds)
            .put("sentinelAttached", sentinelAttached)
            .put("ledgerActiveCount", ledgerActiveCount)
            .put("msSinceWindowChange", msSinceWindowChange ?: JSONObject.NULL)
            .put("windowChangeOrigin", windowChangeOrigin)
            .put("windowChangeRelation", windowChangeRelation)
            .put("msSinceResume", msSinceResume ?: JSONObject.NULL)
            .put("msSinceSelfInteraction", msSinceSelfInteraction ?: JSONObject.NULL)
            .put("msSinceLastAction", msSinceLastAction ?: JSONObject.NULL)
            .put("lastActionKind", lastActionKind ?: JSONObject.NULL)
            .put("lastActionOrigin", lastActionOrigin)
            .put("lastActionRelation", lastActionRelation)
            .put("scrollAxis", scrollAxis)
            .put("lastActionRegionRelation", lastActionRegionRelation)
            .put("sameWindowAsLastAction", sameWindowAsLastAction)
            .toString()
}

internal fun buildTouchYieldPauseDiagnostic(
    reason: String,
    interactionKind: SemanticInteractionKind,
    eventType: Int,
    eventPkg: String?,
    selfPkg: String,
    targetPkg: String?,
    systemUiPackages: Set<String> = emptySet(),
    imePackage: String? = null,
    hasBounds: Boolean,
    sentinelAttachedBefore: Boolean,
    ledgerActiveCount: Int,
    msSinceWindowChange: Long?,
    windowChangePkg: String?,
    msSinceResume: Long?,
    msSinceSelfInteraction: Long?,
    msSinceLastAction: Long?,
    lastActionKind: ScreenActionKind?,
    lastActionPkg: String?,
    scrollDeltaX: Int = 0,
    scrollDeltaY: Int = 0,
    eventBounds: TouchYieldBounds? = null,
    lastActionBounds: TouchYieldBounds? = null,
    eventWindowId: Int? = null,
    lastActionWindowId: Int? = null,
): TouchYieldPauseDiagnostic {
    val normalizedEventPkg = eventPkg?.takeIf(String::isNotBlank)
    val normalizedWindowChangePkg = windowChangePkg?.takeIf(String::isNotBlank)
    val normalizedLastActionPkg = lastActionPkg?.takeIf(String::isNotBlank)
    return TouchYieldPauseDiagnostic(
        reason = reason,
        interactionKind = interactionKind.name,
        eventType = eventType,
        eventOrigin =
            classifyTouchYieldPackageOrigin(
                pkg = normalizedEventPkg,
                selfPkg = selfPkg,
                targetPkg = targetPkg,
                systemUiPackages = systemUiPackages,
                imePackage = imePackage,
            ),
        hasBounds = hasBounds,
        sentinelAttached = sentinelAttachedBefore,
        ledgerActiveCount = ledgerActiveCount,
        msSinceWindowChange = msSinceWindowChange,
        windowChangeOrigin =
            classifyTouchYieldPackageOrigin(
                pkg = normalizedWindowChangePkg,
                selfPkg = selfPkg,
                targetPkg = targetPkg,
                systemUiPackages = systemUiPackages,
                imePackage = imePackage,
            ),
        windowChangeRelation =
            classifyTouchYieldPackageRelation(
                pkg = normalizedWindowChangePkg,
                eventPkg = normalizedEventPkg,
            ),
        msSinceResume = msSinceResume,
        msSinceSelfInteraction = msSinceSelfInteraction,
        msSinceLastAction = msSinceLastAction,
        lastActionKind = lastActionKind?.name,
        lastActionOrigin =
            classifyTouchYieldPackageOrigin(
                pkg = normalizedLastActionPkg,
                selfPkg = selfPkg,
                targetPkg = targetPkg,
                systemUiPackages = systemUiPackages,
                imePackage = imePackage,
            ),
        lastActionRelation =
            classifyTouchYieldPackageRelation(
                pkg = normalizedLastActionPkg,
                eventPkg = normalizedEventPkg,
            ),
        scrollAxis = classifyTouchYieldScrollAxis(interactionKind, scrollDeltaX, scrollDeltaY),
        lastActionRegionRelation = classifyTouchYieldRegionRelation(eventBounds, lastActionBounds),
        sameWindowAsLastAction = classifyTouchYieldWindowRelation(eventWindowId, lastActionWindowId),
    )
}

internal enum class SemanticInteractionKind {
    Click,
    Scroll,
    TextChange,
}

internal const val POST_CLICK_ZERO_DELTA_SCROLL_SETTLE_MS = 900L

internal fun shouldIgnorePostClickZeroDeltaScroll(
    kind: SemanticInteractionKind,
    sentinelAttached: Boolean,
    eventPkg: String?,
    selfPkg: String,
    scrollDeltaX: Int,
    scrollDeltaY: Int,
    nowUptimeMs: Long,
    lastAction: ScreenActionSnapshot?,
    eventWindowId: Int?,
    eventBounds: TouchYieldBounds?,
): Boolean {
    if (kind != SemanticInteractionKind.Scroll || !sentinelAttached) return false
    if (scrollDeltaX != 0 || scrollDeltaY != 0) return false
    val pkg = eventPkg?.takeIf(String::isNotBlank) ?: return false
    if (pkg == selfPkg) return false
    val action = lastAction ?: return false
    if (action.kind != ScreenActionKind.Click) return false
    if (action.packageName != pkg) return false
    if ((nowUptimeMs - action.updatedAtMs) !in 0L..POST_CLICK_ZERO_DELTA_SCROLL_SETTLE_MS) return false
    val validEventWindowId = eventWindowId?.takeIf { it >= 0 } ?: return false
    val validActionWindowId = action.windowId?.takeIf { it >= 0 } ?: return false
    if (validEventWindowId != validActionWindowId) return false
    val validEventBounds = eventBounds?.takeIf(TouchYieldBounds::valid) ?: return false
    val validActionBounds = action.bounds?.takeIf(TouchYieldBounds::valid) ?: return false
    return validEventBounds.intersects(validActionBounds)
}

internal data class TouchYieldBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val valid: Boolean get() = right > left && bottom > top

    fun intersects(other: TouchYieldBounds): Boolean =
        valid && other.valid && left < other.right && right > other.left && top < other.bottom && bottom > other.top
}

internal data class TouchYieldState(
    val active: Boolean = false,
    val paused: Boolean = false,
    val pauseReason: GuidePauseReason? = null,
    val standby: Boolean = false,
) {
    val monitorEnabled: Boolean get() = active && !paused && !standby
}

internal fun GuideVisualBox.toTouchYieldBounds(): TouchYieldBounds? = if (valid) TouchYieldBounds(left, top, right, bottom) else null

internal fun PhoneStep.toScreenActionKind(): ScreenActionKind =
    when (this) {
        PhoneStep.Open -> ScreenActionKind.Click
        PhoneStep.LongClick -> ScreenActionKind.LongClick
        PhoneStep.Forward, PhoneStep.Backward, PhoneStep.ScrollLeft, PhoneStep.ScrollRight -> ScreenActionKind.Scroll
        PhoneStep.Focus -> ScreenActionKind.Focus
        PhoneStep.Insert -> ScreenActionKind.TextInput
    }

internal fun pausedByUserFailure(reason: GuidePauseReason?): JSONObject {
    val detailCode = if (reason != null) "paused_by_user (${reason.wireName})" else "paused_by_user"
    return computerFailure(
        code = "paused_by_user",
        message = "Phone control is paused. Only the user can resume it on the phone; tools cannot resume it.",
        detailCode = detailCode,
    ).apply { if (reason != null) put("reason", reason.wireName) }
}

internal data class GestureOutsidePlan(
    val expectedDownCount: Int,
    val maxDownStartDelayMs: Long,
)

internal data class GestureStrokeTiming(
    val startTimeMs: Long,
    val durationMs: Long,
    val willContinue: Boolean = false,
)

internal fun computeGestureOutsidePlan(strokes: List<Pair<Long, Long>>): GestureOutsidePlan =
    computeGestureOutsidePlanFromTimings(
        strokes.map { (startTimeMs, durationMs) ->
            GestureStrokeTiming(startTimeMs = startTimeMs, durationMs = durationMs)
        },
    )

internal fun computeGestureOutsidePlanFromTimings(strokes: List<GestureStrokeTiming>): GestureOutsidePlan {
    if (strokes.isEmpty()) return GestureOutsidePlan(expectedDownCount = 0, maxDownStartDelayMs = 0L)
    val sorted =
        strokes
            .map { stroke ->
                val start = stroke.startTimeMs.coerceAtLeast(0L)
                Triple(start, start + stroke.durationMs.coerceAtLeast(1L), stroke.willContinue)
            }.sortedWith(compareBy<Triple<Long, Long, Boolean>> { it.first }.thenBy { it.second })
    var expectedDownCount = 1
    var curEnd = sorted[0].second
    var curWillContinue = sorted[0].third
    var maxDownStartDelayMs = sorted[0].first
    for (index in 1 until sorted.size) {
        val (nextStart, nextEnd, nextWillContinue) = sorted[index]
        val continuesPrevious = curWillContinue && nextStart == curEnd
        if (nextStart < curEnd || continuesPrevious) {
            if (nextEnd > curEnd) {
                curEnd = nextEnd
                curWillContinue = nextWillContinue
            } else if (nextEnd == curEnd) {
                curWillContinue = curWillContinue || nextWillContinue
            }
        } else {
            expectedDownCount++
            maxDownStartDelayMs = maxOf(maxDownStartDelayMs, nextStart)
            curEnd = nextEnd
            curWillContinue = nextWillContinue
        }
    }
    return GestureOutsidePlan(expectedDownCount = expectedDownCount, maxDownStartDelayMs = maxDownStartDelayMs)
}

internal data class AutonomousTurnEndResult(
    val removedTurns: Set<PhoneCallScope>,
    val enterStandby: Boolean,
)

internal fun resolveAutonomousTurnEnd(
    closed: Boolean,
    autonomous: Boolean,
    paused: Boolean,
    engagedTurns: Map<PhoneCallScope, Long>,
    sessionId: String?,
    completedScope: PhoneCallScope?,
    bridgeId: Long,
    leaseActive: Boolean,
    activeLeaseOwner: PhoneCallScope? = null,
): AutonomousTurnEndResult {
    if (closed || !autonomous || engagedTurns.isEmpty()) {
        return AutonomousTurnEndResult(emptySet(), enterStandby = false)
    }
    val matched: Set<PhoneCallScope> =
        when {
            completedScope != null ->
                if (completedScope in engagedTurns) setOf(completedScope) else emptySet()
            sessionId != null ->
                engagedTurns
                    .filter { (scope, ownerBridge) ->
                        scope.session == sessionId &&
                            ownerBridge == bridgeId &&
                            (!leaseActive || activeLeaseOwner != scope)
                    }.keys
            else ->
                engagedTurns
                    .filter { (scope, ownerBridge) ->
                        ownerBridge == bridgeId &&
                            (!leaseActive || activeLeaseOwner != scope)
                    }.keys
        }
    if (matched.isEmpty()) {
        return AutonomousTurnEndResult(emptySet(), enterStandby = false)
    }
    // While paused, remove exact completedScope turns AND turns owned by a definitively closed
    // bridge (sessionId == null, completedScope == null, filtered to ownerBridge == bridgeId),
    // while ignoring ambiguous unscoped session detaches and NEVER exiting paused state.
    val confirmedDeadBridgeClose = sessionId == null && completedScope == null
    val removed = if (paused && completedScope == null && !confirmedDeadBridgeClose) emptySet() else matched
    if (removed.isEmpty()) {
        return AutonomousTurnEndResult(emptySet(), enterStandby = false)
    }
    val remainingEmpty = engagedTurns.keys.all { it in removed }
    return AutonomousTurnEndResult(
        removedTurns = removed,
        enterStandby = !paused && remainingEmpty,
    )
}

internal fun rebindAutonomousTurnsBridge(
    engagedTurns: MutableMap<PhoneCallScope, Long>,
    oldBridgeId: Long,
    newBridgeId: Long,
): Int {
    if (oldBridgeId == newBridgeId) return 0
    var count = 0
    engagedTurns.entries.forEach { entry ->
        if (entry.value == oldBridgeId) {
            entry.setValue(newBridgeId)
            count++
        }
    }
    return count
}

internal fun shouldForwardGestureCancelled(
    didSettle: Boolean,
    paused: Boolean,
    closed: Boolean,
): Boolean = didSettle && !paused && !closed

internal fun GestureDescription.toOutsidePlan(): GestureOutsidePlan =
    computeGestureOutsidePlanFromTimings(
        List(strokeCount) { index ->
            val stroke = getStroke(index)
            GestureStrokeTiming(
                startTimeMs = stroke.startTime,
                durationMs = stroke.duration,
                willContinue = stroke.willContinue(),
            )
        },
    )

/**
 * Bounded ledger of Agent-initiated screen actions used to suppress self-echo events without
 * swallowing concurrent user touches longer than necessary.
 *
 * Outside-touch echoes use a public-SDK pigeonhole budget: `FLAG_WATCH_OUTSIDE_TOUCH` fires
 * once per `ACTION_DOWN` (`0 -> 1` active pointers), so each dispatched `Gesture` budgets only
 * [GestureOutsidePlan.expectedDownCount] consumable echoes inside
 * `[maxDownStartDelayMs + OUTSIDE_DOWN_ECHO_WINDOW_MS]` and zeros the window immediately once
 * those echoes are consumed (or after an unconsumed echo window expires).
 *
 * Known platform limits (pending Phase IV real-OEM calibration):
 * - On Android 12+ (`API 31+`), `MotionEvent.ACTION_OUTSIDE` delivers zeroed coordinates
 *   (`FLAG_ZERO_COORDS`) on `FLAG_NOT_TOUCHABLE` overlays, so outside-touch echo filtering
 *   cannot match coordinates and relies solely on the consumable `Gesture` echo budget plus
 *   `GestureResultCallback.onCancelled()`.
 * - Semantic event latencies (`TYPE_VIEW_CLICKED`, `TYPE_VIEW_SCROLLED`, `TYPE_VIEW_TEXT_CHANGED`)
 *   vary across OEM skins (Pixel, One UI, HyperOS, ColorOS, OriginOS).
 */
internal class ScreenActionLedger(
    private val clockMs: () -> Long = SystemClock::uptimeMillis,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private data class Entry(
        val token: Long,
        val kind: ScreenActionKind,
        val packageName: String?,
        val bounds: TouchYieldBounds?,
        val windowId: Int?,
        var inFlight: Boolean,
        var semanticExpiresAtMs: Long,
        var outsideExpiresAtMs: Long,
        var remainingOutsideEchoes: Int,
    )

    private val lock = Any()
    private val entries = ArrayDeque<Entry>()
    private var nextToken = 1L
    private var lastActionToken: Long = 0L
    private var lastActionCanceled: Boolean = false
    private var lastActionKind: ScreenActionKind? = null
    private var lastActionPackage: String? = null
    private var lastActionUpdatedAtMs: Long = 0L
    private var lastActionBounds: TouchYieldBounds? = null
    private var lastActionWindowId: Int? = null
    private var lastActionSettled: Boolean = false

    fun begin(
        kind: ScreenActionKind,
        packageName: String?,
        bounds: TouchYieldBounds? = null,
        outsidePlan: GestureOutsidePlan? = null,
        windowId: Int? = null,
    ): Long =
        synchronized(lock) {
            val now = clockMs()
            pruneExpiredLocked(now)
            while (entries.size >= maxEntries.coerceAtLeast(1)) {
                entries.removeFirst()
            }
            val token = nextToken++
            val normalizedPackage = packageName?.takeIf(String::isNotBlank)
            val normalizedBounds = bounds?.takeIf(TouchYieldBounds::valid)
            val normalizedWindowId = windowId?.takeIf { it >= 0 }
            lastActionToken = token
            lastActionCanceled = false
            lastActionSettled = false
            lastActionKind = kind
            lastActionPackage = normalizedPackage
            lastActionUpdatedAtMs = now
            lastActionBounds = normalizedBounds
            lastActionWindowId = normalizedWindowId
            val remainingOutsideEchoes =
                if (kind == ScreenActionKind.Gesture) {
                    (outsidePlan?.expectedDownCount ?: 1).coerceAtLeast(0)
                } else {
                    0
                }
            val outsideExpiresAtMs =
                if (remainingOutsideEchoes > 0) {
                    val maxDelay = (outsidePlan?.maxDownStartDelayMs ?: 0L).coerceAtLeast(0L)
                    now + maxDelay + OUTSIDE_DOWN_ECHO_WINDOW_MS
                } else {
                    now
                }
            entries.addLast(
                Entry(
                    token = token,
                    kind = kind,
                    packageName = normalizedPackage,
                    bounds = normalizedBounds,
                    windowId = normalizedWindowId,
                    inFlight = true,
                    semanticExpiresAtMs = now + DEFAULT_IN_FLIGHT_MAX_MS,
                    outsideExpiresAtMs = outsideExpiresAtMs,
                    remainingOutsideEchoes = remainingOutsideEchoes,
                ),
            )
            token
        }

    fun finish(
        token: Long,
        semanticEchoWindowMs: Long? = null,
        outsideEchoWindowMs: Long? = null,
    ) {
        synchronized(lock) {
            val now = clockMs()
            val entry = entries.firstOrNull { it.token == token } ?: return
            if (!entry.inFlight) return
            entry.inFlight = false
            lastActionToken = entry.token
            lastActionCanceled = false
            lastActionSettled = true
            lastActionKind = entry.kind
            lastActionPackage = entry.packageName
            lastActionUpdatedAtMs = now
            lastActionBounds = entry.bounds
            lastActionWindowId = entry.windowId
            val semWindow = (semanticEchoWindowMs ?: entry.kind.semanticEchoWindowMs).coerceAtLeast(0L)
            entry.semanticExpiresAtMs = if (semWindow == 0L) Long.MIN_VALUE else now + semWindow
            when {
                entry.remainingOutsideEchoes <= 0 -> {
                    entry.remainingOutsideEchoes = 0
                    entry.outsideExpiresAtMs = now
                }
                outsideEchoWindowMs != null && outsideEchoWindowMs <= 0L -> {
                    entry.remainingOutsideEchoes = 0
                    entry.outsideExpiresAtMs = now
                }
                now > entry.outsideExpiresAtMs -> {
                    entry.remainingOutsideEchoes = 0
                    entry.outsideExpiresAtMs = now
                }
                outsideEchoWindowMs != null -> {
                    entry.outsideExpiresAtMs = now + outsideEchoWindowMs
                }
                else -> {
                    entry.outsideExpiresAtMs = minOf(entry.outsideExpiresAtMs, now + entry.kind.outsideTouchEchoWindowMs)
                }
            }
            pruneExpiredLocked(now)
        }
    }

    fun cancel(token: Long) {
        synchronized(lock) {
            entries.removeAll { it.token == token }
            if (lastActionToken == token) {
                lastActionCanceled = true
                lastActionSettled = false
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    fun resetSettledAction() {
        synchronized(lock) {
            lastActionSettled = false
        }
    }

    fun resetHistory() {
        synchronized(lock) {
            lastActionToken = 0L
            lastActionCanceled = false
            lastActionSettled = false
            lastActionKind = null
            lastActionPackage = null
            lastActionUpdatedAtMs = 0L
            lastActionBounds = null
            lastActionWindowId = null
        }
    }

    fun lastActionSnapshot(): ScreenActionSnapshot? =
        synchronized(lock) {
            val kind = lastActionKind ?: return@synchronized null
            ScreenActionSnapshot(
                kind = kind,
                packageName = lastActionPackage,
                updatedAtMs = lastActionUpdatedAtMs,
                bounds = lastActionBounds,
                windowId = lastActionWindowId,
            )
        }

    fun lastSettledActionSnapshot(): ScreenActionSnapshot? =
        synchronized(lock) {
            if (!lastActionSettled || lastActionCanceled) return@synchronized null
            val kind = lastActionKind ?: return@synchronized null
            ScreenActionSnapshot(
                kind = kind,
                packageName = lastActionPackage,
                updatedAtMs = lastActionUpdatedAtMs,
                bounds = lastActionBounds,
                windowId = lastActionWindowId,
            )
        }

    fun activeCount(): Int =
        synchronized(lock) {
            pruneExpiredLocked(clockMs())
            entries.size
        }

    fun shouldSuppressOutsideTouch(): Boolean =
        synchronized(lock) {
            val now = clockMs()
            pruneExpiredLocked(now)
            entries.any { it.kind == ScreenActionKind.Gesture && it.remainingOutsideEchoes > 0 && now <= it.outsideExpiresAtMs }
        }

    fun consumeOutsideTouchEcho(): Boolean =
        synchronized(lock) {
            val now = clockMs()
            pruneExpiredLocked(now)
            val entry =
                entries.firstOrNull {
                    it.kind == ScreenActionKind.Gesture && it.remainingOutsideEchoes > 0 && now <= it.outsideExpiresAtMs
                } ?: return false
            entry.remainingOutsideEchoes--
            if (entry.remainingOutsideEchoes <= 0) {
                entry.remainingOutsideEchoes = 0
                entry.outsideExpiresAtMs = now
            }
            pruneExpiredLocked(now)
            true
        }

    fun shouldSuppressSemantic(
        interaction: SemanticInteractionKind,
        packageName: String?,
        bounds: TouchYieldBounds? = null,
    ): Boolean =
        synchronized(lock) {
            val now = clockMs()
            pruneExpiredLocked(now)
            val eventPkg = packageName?.takeIf(String::isNotBlank)
            val eventBounds = bounds?.takeIf(TouchYieldBounds::valid)
            entries.any { entry ->
                now <= entry.semanticExpiresAtMs &&
                    matchesSemantic(entry.kind, interaction) &&
                    (entry.packageName == null || eventPkg == null || entry.packageName == eventPkg) &&
                    (entry.bounds == null || eventBounds == null || entry.bounds.intersects(eventBounds))
            }
        }

    private fun matchesSemantic(
        actionKind: ScreenActionKind,
        interaction: SemanticInteractionKind,
    ): Boolean =
        when (interaction) {
            SemanticInteractionKind.Click ->
                actionKind == ScreenActionKind.Click ||
                    actionKind == ScreenActionKind.LongClick ||
                    actionKind == ScreenActionKind.Gesture
            SemanticInteractionKind.Scroll ->
                actionKind == ScreenActionKind.Scroll ||
                    actionKind == ScreenActionKind.Gesture
            SemanticInteractionKind.TextChange ->
                actionKind == ScreenActionKind.TextInput
        }

    private fun pruneExpiredLocked(now: Long) {
        val iter = entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val semanticAlive = now <= entry.semanticExpiresAtMs
            val outsideAlive = entry.remainingOutsideEchoes > 0 && now <= entry.outsideExpiresAtMs
            if (!semanticAlive && !outsideAlive) {
                iter.remove()
            }
        }
    }

    companion object {
        const val MAX_ENTRIES = 12
        const val DEFAULT_IN_FLIGHT_MAX_MS = 2_000L
        const val OUTSIDE_DOWN_ECHO_WINDOW_MS = 180L
    }
}

/**
 * Pure-JVM touch-yield state machine.
 *
 * Guarantees:
 * - Monitoring is enabled strictly while [TouchYieldState.active] && ![TouchYieldState.paused] && ![TouchYieldState.standby].
 * - Pause preserves the active task/session and clears pending echo entries.
 * - Resume occurs exclusively via explicit [resume]. Idle, timeout, or window changes never resume.
 */
internal class TouchYieldController(
    private val ledger: ScreenActionLedger = ScreenActionLedger(),
    private val onStateChanged: (TouchYieldState) -> Unit = {},
) {
    @Volatile
    private var current = TouchYieldState()
    private var retainedPause: GuidePauseRecord? = null

    @Volatile
    var lastPauseDiagnostic: TouchYieldPauseDiagnostic? = null
        private set

    val state: TouchYieldState get() = current
    val isGuiding: Boolean get() = current.active
    val isPaused: Boolean get() = current.paused
    val isStandby: Boolean get() = current.standby
    val pauseReason: GuidePauseReason? get() = current.pauseReason
    val isMonitorEnabled: Boolean get() = current.monitorEnabled

    fun recordPauseDiagnostic(diag: TouchYieldPauseDiagnostic) {
        lastPauseDiagnostic = diag
    }

    fun activeLedgerCount(): Int = ledger.activeCount()

    fun lastActionSnapshot(): ScreenActionSnapshot? = ledger.lastActionSnapshot()

    fun lastSettledActionSnapshot(): ScreenActionSnapshot? = ledger.lastSettledActionSnapshot()

    fun onSessionStarted(
        standby: Boolean = false,
        pauseRecord: GuidePauseRecord? = null,
    ) {
        lastPauseDiagnostic = null
        ledger.clear()
        ledger.resetHistory()
        retainedPause = pauseRecord
        val reason = pauseRecord?.restore()
        update(TouchYieldState(active = true, paused = reason != null, pauseReason = reason, standby = standby && reason == null))
    }

    fun onSessionStopped(stopSaved: Boolean? = null) {
        if (stopSaved == true) retainedPause?.forget()
        if (stopSaved == false && !isPaused) retainedPause?.pause(GuidePauseReason.Manual)
        retainedPause = null
        lastPauseDiagnostic = null
        ledger.clear()
        ledger.resetHistory()
        update(TouchYieldState(active = false, paused = false, pauseReason = null, standby = false))
    }

    fun engage(): Boolean {
        if (!current.active || current.paused || !current.standby) return false
        ledger.clear()
        ledger.resetSettledAction()
        update(TouchYieldState(active = true, paused = false, pauseReason = null, standby = false))
        return true
    }

    fun enterStandby(): Boolean {
        if (!current.active || current.paused || current.standby) return false
        ledger.clear()
        ledger.resetSettledAction()
        update(TouchYieldState(active = true, paused = false, pauseReason = null, standby = true))
        return true
    }

    fun pause(reason: GuidePauseReason = GuidePauseReason.Manual): Boolean {
        if (!current.active || current.paused) return false
        ledger.clear()
        ledger.resetSettledAction()
        retainedPause?.pause(reason)
        update(TouchYieldState(active = true, paused = true, pauseReason = reason, standby = false))
        return true
    }

    fun resume(standby: Boolean = false): Boolean {
        if (!current.active || !current.paused) return false
        if (retainedPause?.resume() == false) return false
        lastPauseDiagnostic = null
        ledger.clear()
        ledger.resetSettledAction()
        update(TouchYieldState(active = true, paused = false, pauseReason = null, standby = standby))
        return true
    }

    fun onOutsideTouch(): Boolean {
        if (!current.monitorEnabled) return false
        if (ledger.consumeOutsideTouchEcho()) return false
        return pause(GuidePauseReason.UserTouch)
    }

    fun onSemanticInteraction(
        kind: SemanticInteractionKind,
        packageName: String?,
        bounds: TouchYieldBounds? = null,
    ): Boolean {
        if (!current.monitorEnabled) return false
        if (ledger.shouldSuppressSemantic(kind, packageName, bounds)) return false
        return pause(GuidePauseReason.UserInteraction)
    }

    fun onGestureCancelled(): Boolean {
        if (!current.monitorEnabled) return false
        return pause(GuidePauseReason.GestureCancelled)
    }

    fun beginAction(
        kind: ScreenActionKind,
        packageName: String?,
        bounds: TouchYieldBounds? = null,
        outsidePlan: GestureOutsidePlan? = null,
        windowId: Int? = null,
    ): Long = ledger.begin(kind, packageName, bounds, outsidePlan, windowId)

    fun finishAction(
        token: Long,
        semanticEchoWindowMs: Long? = null,
        outsideEchoWindowMs: Long? = null,
    ) = ledger.finish(token, semanticEchoWindowMs, outsideEchoWindowMs)

    fun cancelAction(token: Long) = ledger.cancel(token)

    fun pausedError(): JSONObject = pausedByUserFailure(current.pauseReason)

    private fun update(next: TouchYieldState) {
        if (next == current) return
        current = next
        onStateChanged(next)
    }
}

internal const val SEMANTIC_INTERACTION_EVENT_MASK =
    AccessibilityEvent.TYPE_VIEW_CLICKED or
        AccessibilityEvent.TYPE_VIEW_SCROLLED or
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED

internal fun semanticInteractionKindForEvent(eventType: Int): SemanticInteractionKind? =
    when (eventType) {
        AccessibilityEvent.TYPE_VIEW_CLICKED -> SemanticInteractionKind.Click
        AccessibilityEvent.TYPE_VIEW_SCROLLED -> SemanticInteractionKind.Scroll
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> SemanticInteractionKind.TextChange
        else -> null
    }

internal fun computeTouchYieldEventTypes(
    currentEventTypes: Int,
    baseEventTypes: Int,
    enabled: Boolean,
): Int =
    if (enabled) {
        currentEventTypes or SEMANTIC_INTERACTION_EVENT_MASK
    } else {
        (currentEventTypes and SEMANTIC_INTERACTION_EVENT_MASK.inv()) or (baseEventTypes and SEMANTIC_INTERACTION_EVENT_MASK.inv())
    }

/**
 * Passive 1x1 transparent `TYPE_ACCESSIBILITY_OVERLAY` sentinel that observes outside touches
 * via `MotionEvent.ACTION_OUTSIDE` while remaining completely non-touchable (`FLAG_NOT_TOUCHABLE`)
 * and invisible to TalkBack. The user's first touch passes directly to the underlying app.
 */
internal class TouchYieldSentinelOverlay(
    private val service: AccessibilityService,
    private val windowManagerProvider: () -> WindowManager?,
    private val onOutsideTouch: () -> Unit,
) {
    private var sentinelView: View? = null
    private var attachedManager: WindowManager? = null
    private var baseEventTypes: Int? = null
    private var dispatchingOutsideTouchDepth: Int = 0

    val isAttached: Boolean get() = sentinelView != null

    fun setMonitoringEnabled(enabled: Boolean) {
        check(Looper.myLooper() == Looper.getMainLooper())
        syncSemanticEventTypes(enabled)
        if (enabled) attach() else detach()
    }

    private fun syncSemanticEventTypes(enabled: Boolean) {
        val info: AccessibilityServiceInfo = runCatching { service.serviceInfo }.getOrNull() ?: return
        val base = baseEventTypes ?: (info.eventTypes and SEMANTIC_INTERACTION_EVENT_MASK.inv()).also { baseEventTypes = it }
        val desired = computeTouchYieldEventTypes(info.eventTypes, base, enabled)
        if (info.eventTypes != desired) {
            info.eventTypes = desired
            runCatching { service.serviceInfo = info }
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attach() {
        if (sentinelView != null) return
        val manager = windowManagerProvider() ?: return
        val view =
            object : View(service) {
                override fun onDetachedFromWindow() {
                    super.onDetachedFromWindow()
                    if (sentinelView === this) {
                        sentinelView = null
                        attachedManager = null
                    }
                }
            }.apply {
                alpha = 0f
                isClickable = false
                isFocusable = false
                isFocusableInTouchMode = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setOnTouchListener { view, event ->
                    if (sentinelView === view && event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                        dispatchingOutsideTouchDepth++
                        try {
                            onOutsideTouch()
                        } finally {
                            dispatchingOutsideTouchDepth--
                        }
                    }
                    false
                }
            }
        val params =
            WindowManager
                .LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                    PixelFormat.TRANSPARENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                    title = "TouchYieldSentinel"
                }
        val added =
            try {
                manager.addView(view, params)
                true
            } catch (_: WindowManager.BadTokenException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            } catch (_: IllegalStateException) {
                false
            }
        if (added) {
            sentinelView = view
            attachedManager = manager
        }
    }

    private fun detach() {
        val view = sentinelView ?: return
        val manager = attachedManager
        sentinelView = null
        attachedManager = null
        if (manager != null) {
            if (dispatchingOutsideTouchDepth > 0) {
                runCatching { manager.removeView(view) }
            } else {
                runCatching { manager.removeViewImmediate(view) }
            }
        }
    }
}

internal fun AccessibilityEvent.extractTouchYieldBounds(): TouchYieldBounds? {
    val node = runCatching { source }.getOrNull() ?: return null
    return try {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) null else TouchYieldBounds(rect.left, rect.top, rect.right, rect.bottom)
    } catch (_: RuntimeException) {
        null
    } finally {
        runCatching { node.recycle() }
    }
}
