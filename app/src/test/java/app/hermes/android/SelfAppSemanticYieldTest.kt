package app.hermes.android

import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfAppSemanticYieldTest {
    private val selfPkg = "app.hermes.android"
    private val systemUiPkg = "com.android.systemui"
    private val targetPkg = "com.android.chrome"
    private val interactionWindowMs = PhoneAssistService.SELF_APP_USER_INTERACTION_WINDOW_MS

    @Test
    fun bannerUnmountScrollAfterResumeIsIgnoredWhenTapPrecededOrMatchedResume() {
        val resumeAt = 10_000L
        val graceUntil = resumeAt + 250L

        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = resumeAt + 16L,
                resumeClickGraceUntilMs = graceUntil,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = resumeAt - 20L,
                isSoleFocusedTrackedSelfAppWindow = true,
            ),
        )
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = resumeAt + 16L,
                resumeClickGraceUntilMs = graceUntil,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = resumeAt,
                isSoleFocusedTrackedSelfAppWindow = true,
            ),
        )
    }

    @Test
    fun untouchedStreamingScrollInSelfAppIsIgnoredOnlyWhenSentinelAttached() {
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = 5_000L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = 0L,
                lastSelfAppInteractionAtMs = 0L,
                isSoleFocusedTrackedSelfAppWindow = true,
            ),
        )
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = 15_000L,
                resumeClickGraceUntilMs = 10_250L,
                lastResumeAtMs = 10_000L,
                lastSelfAppInteractionAtMs = 0L,
                isSoleFocusedTrackedSelfAppWindow = true,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = false,
                nowUptimeMs = 5_000L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = 0L,
                lastSelfAppInteractionAtMs = 0L,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = false,
                nowUptimeMs = 10_016L,
                resumeClickGraceUntilMs = 10_250L,
                lastResumeAtMs = 10_000L,
                lastSelfAppInteractionAtMs = 0L,
            ),
        )
    }

    @Test
    fun textChangeInSelfAppIsNeverIgnored() {
        val resumeAt = 1_000L
        val graceUntil = resumeAt + 250L
        for (sentinelAttached in listOf(true, false)) {
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.TextChange,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    sentinelAttached = sentinelAttached,
                    nowUptimeMs = 500L,
                    resumeClickGraceUntilMs = 0L,
                    lastResumeAtMs = 0L,
                    lastSelfAppInteractionAtMs = 0L,
                ),
            )
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.TextChange,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    sentinelAttached = sentinelAttached,
                    nowUptimeMs = resumeAt + 16L,
                    resumeClickGraceUntilMs = graceUntil,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = 0L,
                ),
            )
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.TextChange,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    sentinelAttached = sentinelAttached,
                    nowUptimeMs = resumeAt + interactionWindowMs + 1_500L,
                    resumeClickGraceUntilMs = graceUntil,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = 0L,
                ),
            )
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.TextChange,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    sentinelAttached = sentinelAttached,
                    nowUptimeMs = resumeAt + interactionWindowMs + 1_500L,
                    resumeClickGraceUntilMs = graceUntil,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = resumeAt + 100L,
                ),
            )
        }
    }

    @Test
    fun postResumeSelfAppScrollInteractionWithinWindowAllowsPause() {
        val resumeAt = 1_000L
        val interactionAt = resumeAt + 2_000L
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = interactionAt + 20L,
                resumeClickGraceUntilMs = resumeAt + 250L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = interactionAt,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = interactionAt + interactionWindowMs,
                resumeClickGraceUntilMs = resumeAt + 250L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = interactionAt,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = resumeAt + 1L,
                resumeClickGraceUntilMs = resumeAt + 250L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = resumeAt + 1L,
            ),
        )
    }

    @Test
    fun interactionBeforeFirstResumeAllowsSelfAppScrollPauseWithinWindow() {
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = 5_020L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = 0L,
                lastSelfAppInteractionAtMs = 5_000L,
            ),
        )
    }

    @Test
    fun staleAndFutureSelfAppScrollInteractionsRemainIgnored() {
        val resumeAt = 10_000L
        val interactionAt = 11_000L
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = interactionAt + interactionWindowMs + 1L,
                resumeClickGraceUntilMs = resumeAt + 250L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = interactionAt,
                isSoleFocusedTrackedSelfAppWindow = true,
            ),
        )
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = interactionAt - 1L,
                resumeClickGraceUntilMs = resumeAt + 250L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = interactionAt,
                isSoleFocusedTrackedSelfAppWindow = true,
            ),
        )
    }

    @Test
    fun selfAppAndSystemUiClicksRespectResumeGraceWindowOnly() {
        val resumeAt = 10_000L
        val graceUntil = resumeAt + 250L
        for (sentinelAttached in listOf(true, false)) {
            for (pkg in listOf(selfPkg, systemUiPkg)) {
                assertTrue(
                    shouldIgnoreSelfAppSemanticEvent(
                        kind = SemanticInteractionKind.Click,
                        eventPkg = pkg,
                        selfPkg = selfPkg,
                        sentinelAttached = sentinelAttached,
                        nowUptimeMs = resumeAt,
                        resumeClickGraceUntilMs = graceUntil,
                        lastResumeAtMs = resumeAt,
                        lastSelfAppInteractionAtMs = resumeAt + 10L,
                    ),
                )
                assertTrue(
                    shouldIgnoreSelfAppSemanticEvent(
                        kind = SemanticInteractionKind.Click,
                        eventPkg = pkg,
                        selfPkg = selfPkg,
                        sentinelAttached = sentinelAttached,
                        nowUptimeMs = graceUntil - 1L,
                        resumeClickGraceUntilMs = graceUntil,
                        lastResumeAtMs = resumeAt,
                        lastSelfAppInteractionAtMs = 0L,
                    ),
                )
                assertFalse(
                    shouldIgnoreSelfAppSemanticEvent(
                        kind = SemanticInteractionKind.Click,
                        eventPkg = pkg,
                        selfPkg = selfPkg,
                        sentinelAttached = sentinelAttached,
                        nowUptimeMs = graceUntil,
                        resumeClickGraceUntilMs = graceUntil,
                        lastResumeAtMs = resumeAt,
                        lastSelfAppInteractionAtMs = 0L,
                    ),
                )
            }
        }
    }

    @Test
    fun targetAppEmptyAndNullPackageEventsAreNeverIgnored() {
        val resumeAt = 10_000L
        val graceUntil = resumeAt + 250L
        for (sentinelAttached in listOf(true, false)) {
            for (pkg in listOf(targetPkg, "", null)) {
                for (kind in SemanticInteractionKind.entries) {
                    assertFalse(
                        shouldIgnoreSelfAppSemanticEvent(
                            kind = kind,
                            eventPkg = pkg,
                            selfPkg = selfPkg,
                            sentinelAttached = sentinelAttached,
                            nowUptimeMs = resumeAt + 16L,
                            resumeClickGraceUntilMs = graceUntil,
                            lastResumeAtMs = resumeAt,
                            lastSelfAppInteractionAtMs = 0L,
                        ),
                    )
                }
            }
        }
    }

    @Test
    fun preEngageTapBeforeMonitorEnabledIsIgnoredForScrollWhenSentinelAttached() {
        val resumeAt = 1_000L
        val monitorEnabledAt = 1_500L
        for (tapAt in listOf(monitorEnabledAt - 100L, monitorEnabledAt)) {
            assertTrue(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.Scroll,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    sentinelAttached = true,
                    nowUptimeMs = monitorEnabledAt + 200L,
                    resumeClickGraceUntilMs = 0L,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = tapAt,
                    lastMonitorEnabledAtMs = monitorEnabledAt,
                    isSoleFocusedTrackedSelfAppWindow = true,
                ),
            )
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.Scroll,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    sentinelAttached = false,
                    nowUptimeMs = monitorEnabledAt + 200L,
                    resumeClickGraceUntilMs = 0L,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = tapAt,
                    lastMonitorEnabledAtMs = monitorEnabledAt,
                ),
            )
        }
    }

    @Test
    fun postEngageInteractionWithinWindowAllowsSelfAppScrollPause() {
        val resumeAt = 1_000L
        val monitorEnabledAt = 1_500L
        val interactionAt = monitorEnabledAt + 1L
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = interactionAt + 20L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = interactionAt,
                lastMonitorEnabledAtMs = monitorEnabledAt,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = interactionAt + interactionWindowMs,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = interactionAt,
                lastMonitorEnabledAtMs = monitorEnabledAt,
            ),
        )
    }

    @Test
    fun resumeBaselineStillDominatesWhenLaterThanMonitorEnabled() {
        val monitorEnabledAt = 1_500L
        val resumeAt = 2_000L
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = resumeAt + 50L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = resumeAt - 200L,
                lastMonitorEnabledAtMs = monitorEnabledAt,
                isSoleFocusedTrackedSelfAppWindow = true,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = resumeAt + 50L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = resumeAt + 1L,
                lastMonitorEnabledAtMs = monitorEnabledAt,
            ),
        )
    }

    @Test
    fun realInputActionHelpersAcceptRealActionsAndRejectNonUserActions() {
        val touchAccepted =
            listOf(
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP,
            )
        val rejectedMotion =
            listOf(
                MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_HOVER_MOVE,
                MotionEvent.ACTION_HOVER_ENTER,
                MotionEvent.ACTION_HOVER_EXIT,
            )
        val genericAccepted =
            listOf(
                MotionEvent.ACTION_SCROLL,
                MotionEvent.ACTION_BUTTON_PRESS,
                MotionEvent.ACTION_BUTTON_RELEASE,
            )

        val trackballAccepted =
            listOf(
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_SCROLL,
            )
        val trackballRejected =
            listOf(
                MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_HOVER_MOVE,
                MotionEvent.ACTION_OUTSIDE,
            )

        for (action in touchAccepted) assertTrue(shouldNoteSelfAppTouchAction(action))
        for (action in rejectedMotion) assertFalse(shouldNoteSelfAppTouchAction(action))
        for (action in genericAccepted) assertTrue(shouldNoteSelfAppGenericMotionAction(action))
        for (action in rejectedMotion) assertFalse(shouldNoteSelfAppGenericMotionAction(action))
        for (action in trackballAccepted) assertTrue(shouldNoteSelfAppTrackballAction(action))
        for (action in trackballRejected) assertFalse(shouldNoteSelfAppTrackballAction(action))
        assertTrue(shouldNoteSelfAppKeyAction(KeyEvent.ACTION_DOWN))
        assertFalse(shouldNoteSelfAppKeyAction(KeyEvent.ACTION_UP))
    }

    @Test
    fun nonSelfSystemSettingsAndDialogSemanticEventsAreNeverIgnoredAndRealTakeoverStillYields() {
        val nowMs = 50_000L
        val nonSelfPackages =
            listOf(
                systemUiPkg,
                "com.android.settings",
                "android",
                "com.google.android.permissioncontroller",
                targetPkg,
            )
        for (pkg in nonSelfPackages) {
            for (kind in SemanticInteractionKind.entries) {
                // Past the explicit post-resume Click grace, no non-self event is ever suppressed.
                assertFalse(
                    "$pkg/$kind must never be ignored outside post-resume Click grace",
                    shouldIgnoreSelfAppSemanticEvent(
                        kind = kind,
                        eventPkg = pkg,
                        selfPkg = selfPkg,
                        sentinelAttached = true,
                        nowUptimeMs = nowMs,
                        resumeClickGraceUntilMs = nowMs - 1L,
                        lastResumeAtMs = nowMs - 1_000L,
                        lastSelfAppInteractionAtMs = nowMs - 10L,
                    ),
                )
            }
            // Even during the 250ms post-resume Click grace, Scroll and TextChange are never ignored.
            for (nonClick in listOf(SemanticInteractionKind.Scroll, SemanticInteractionKind.TextChange)) {
                assertFalse(
                    "$pkg/$nonClick must never be ignored during resume Click grace",
                    shouldIgnoreSelfAppSemanticEvent(
                        kind = nonClick,
                        eventPkg = pkg,
                        selfPkg = selfPkg,
                        sentinelAttached = true,
                        nowUptimeMs = nowMs,
                        resumeClickGraceUntilMs = nowMs + 250L,
                        lastResumeAtMs = nowMs,
                        lastSelfAppInteractionAtMs = 0L,
                    ),
                )
            }
        }
        // During post-resume Click grace, Settings, framework dialogs, permission resolvers, and target apps still yield.
        for (pkg in listOf("com.android.settings", "android", "com.google.android.permissioncontroller", targetPkg)) {
            assertFalse(
                "$pkg Click must still yield during resume Click grace",
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.Click,
                    eventPkg = pkg,
                    selfPkg = selfPkg,
                    sentinelAttached = true,
                    nowUptimeMs = nowMs,
                    resumeClickGraceUntilMs = nowMs + 250L,
                    lastResumeAtMs = nowMs,
                    lastSelfAppInteractionAtMs = 0L,
                ),
            )
        }
        // Real self-app takeover (recent user interaction after monitor re-enable, or detached sentinel) is never ignored.
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = nowMs,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = nowMs - 1_000L,
                lastSelfAppInteractionAtMs = nowMs - 50L,
                lastMonitorEnabledAtMs = nowMs - 200L,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = false,
                nowUptimeMs = nowMs,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = nowMs - 1_000L,
                lastSelfAppInteractionAtMs = 0L,
                lastMonitorEnabledAtMs = nowMs - 200L,
                isSoleFocusedTrackedSelfAppWindow = true,
            ),
        )
    }

    @Test
    fun scrollSuppressionFailsClosedWhenWindowIsNotSoleFocusedTrackedSelfAppWindow() {
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = 5_000L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = 0L,
                lastSelfAppInteractionAtMs = 0L,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = 5_000L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = 0L,
                lastSelfAppInteractionAtMs = 0L,
                isSoleFocusedTrackedSelfAppWindow = false,
            ),
        )
    }

    @Test
    fun singleRootSelfAppActivityWindowGuardRejectsDialogsPopupsAndOverlays() {
        val mainWin = SelfAppWindowSnapshot(id = 10, type = AccessibilityWindowInfo.TYPE_APPLICATION, packageName = selfPkg)
        val overlay =
            SelfAppWindowSnapshot(id = 11, type = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, packageName = selfPkg)
        val systemBar =
            SelfAppWindowSnapshot(id = 12, type = AccessibilityWindowInfo.TYPE_SYSTEM, packageName = systemUiPkg)
        val otherApp =
            SelfAppWindowSnapshot(id = 13, type = AccessibilityWindowInfo.TYPE_APPLICATION, packageName = targetPkg)
        assertTrue(isSingleRootSelfAppActivityWindow(10, selfPkg, listOf(mainWin, overlay, systemBar, otherApp)))
        assertFalse(isSingleRootSelfAppActivityWindow(11, selfPkg, listOf(mainWin, overlay, systemBar)))
        assertFalse(isSingleRootSelfAppActivityWindow(12, selfPkg, listOf(mainWin, systemBar)))

        val dialogWin = SelfAppWindowSnapshot(id = 14, type = AccessibilityWindowInfo.TYPE_APPLICATION, packageName = selfPkg)
        assertFalse(isSingleRootSelfAppActivityWindow(10, selfPkg, listOf(mainWin, dialogWin)))
        assertFalse(isSingleRootSelfAppActivityWindow(14, selfPkg, listOf(mainWin, dialogWin)))

        assertFalse(
            isSingleRootSelfAppActivityWindow(
                10,
                selfPkg,
                listOf(mainWin.copy(hasParent = true)),
            ),
        )
        assertFalse(
            isSingleRootSelfAppActivityWindow(
                10,
                selfPkg,
                listOf(mainWin.copy(childCount = 1)),
            ),
        )
        assertFalse(
            isSingleRootSelfAppActivityWindow(
                10,
                selfPkg,
                listOf(mainWin.copy(displayId = Display.DEFAULT_DISPLAY + 1)),
            ),
        )
        assertFalse(
            isSingleRootSelfAppActivityWindow(
                10,
                selfPkg,
                listOf(mainWin.copy(packageName = null)),
            ),
        )
        assertFalse(isSingleRootSelfAppActivityWindow(AccessibilityWindowInfo.UNDEFINED_WINDOW_ID, selfPkg, listOf(mainWin)))
        assertFalse(isSingleRootSelfAppActivityWindow(99, selfPkg, listOf(mainWin)))
    }
}
