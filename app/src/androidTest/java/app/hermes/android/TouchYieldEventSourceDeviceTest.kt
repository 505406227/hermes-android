package app.hermes.android

import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class TouchYieldEventSourceDeviceTest {
    @Suppress("DEPRECATION")
    private fun <T> withAccessibilityEvent(
        eventType: Int,
        packageName: String?,
        className: String? = null,
        block: (AccessibilityEvent) -> T,
    ): T {
        val event = AccessibilityEvent.obtain(eventType)
        event.packageName = packageName
        event.className = className
        return try {
            block(event)
        } finally {
            event.recycle()
        }
    }

    @Test
    fun appLaunchFocusAndGlobalActionYieldConservativelyOnApi34() {
        val controller = TouchYieldController(ScreenActionLedger(clockMs = SystemClock::uptimeMillis))
        controller.onSessionStarted()
        assertEquals(0L, ScreenActionKind.AppLaunch.semanticEchoWindowMs)
        assertEquals(0L, ScreenActionKind.Focus.semanticEchoWindowMs)

        val launchToken = controller.beginAction(ScreenActionKind.AppLaunch, "com.example.alpha")
        controller.finishAction(launchToken)
        assertEquals(ScreenActionKind.AppLaunch, controller.lastActionSnapshot()?.kind)

        withAccessibilityEvent(
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            "com.example.alpha",
            "android.widget.ScrollView",
        ) { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertTrue(controller.onSemanticInteraction(kind, event.packageName?.toString()))
        }
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        assertTrue(controller.resume())

        val launchToken2 = controller.beginAction(ScreenActionKind.AppLaunch, "com.example.alpha")
        controller.finishAction(launchToken2)
        withAccessibilityEvent(
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            "com.example.alpha",
            "android.widget.EditText",
        ) { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertTrue(controller.onSemanticInteraction(kind, event.packageName?.toString()))
        }
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        assertTrue(controller.resume())

        val launchToken3 = controller.beginAction(ScreenActionKind.AppLaunch, "com.example.alpha")
        controller.finishAction(launchToken3)
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        assertTrue(controller.resume())

        val focusBounds = TouchYieldBounds(20, 40, 320, 140)
        val focusToken = controller.beginAction(ScreenActionKind.Focus, "com.example.alpha", focusBounds)
        controller.finishAction(focusToken)
        withAccessibilityEvent(
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            "com.example.alpha",
            "android.widget.EditText",
        ) { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertTrue(
                controller.onSemanticInteraction(
                    kind,
                    event.packageName?.toString(),
                    TouchYieldBounds(60, 60, 180, 120),
                ),
            )
        }
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        assertTrue(controller.resume())

        val globalToken = controller.beginAction(ScreenActionKind.GlobalAction, "com.example.alpha")
        controller.finishAction(globalToken)
        withAccessibilityEvent(
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            "com.example.launcher",
            "android.view.ViewGroup",
        ) { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertTrue(controller.onSemanticInteraction(kind, event.packageName?.toString()))
        }
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        assertTrue(controller.resume())

        val globalToken2 = controller.beginAction(ScreenActionKind.GlobalAction, "com.example.alpha")
        controller.finishAction(globalToken2)
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
    }

    @Test
    fun diagnosticCapturesPreDetachSentinelAndUsesOptInCategorizedSinkOnApi34() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        var sentinelAttached = false
        val controller =
            TouchYieldController(ScreenActionLedger(clockMs = SystemClock::uptimeMillis)) { state ->
                sentinelAttached = state.monitorEnabled
            }
        controller.onSessionStarted()
        assertTrue(sentinelAttached)

        val globalToken = controller.beginAction(ScreenActionKind.GlobalAction, "com.example.alpha")
        controller.finishAction(globalToken)
        val now = SystemClock.uptimeMillis()
        val sentinelAttachedBefore = sentinelAttached
        val activeCountBefore = controller.activeLedgerCount()
        val lastActionBefore = controller.lastActionSnapshot()
        assertTrue(sentinelAttachedBefore)
        assertEquals(1, activeCountBefore)
        assertNotNull(lastActionBefore)
        assertEquals(ScreenActionKind.GlobalAction, lastActionBefore?.kind)

        withAccessibilityEvent(
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            "com.example.beta",
            "android.widget.Button",
        ) { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertTrue(controller.onSemanticInteraction(kind, event.packageName?.toString()))
            assertFalse(sentinelAttached)
            val diag =
                buildTouchYieldPauseDiagnostic(
                    reason = (controller.pauseReason ?: GuidePauseReason.UserInteraction).wireName,
                    interactionKind = kind,
                    eventType = event.eventType,
                    eventPkg = event.packageName?.toString(),
                    selfPkg = ctx.packageName,
                    targetPkg = "com.example.alpha",
                    systemUiPackages = setOf("com.android.systemui"),
                    imePackage = "com.example.ime",
                    hasBounds = false,
                    sentinelAttachedBefore = sentinelAttachedBefore,
                    ledgerActiveCount = activeCountBefore,
                    msSinceWindowChange = null,
                    windowChangePkg = null,
                    msSinceResume = null,
                    msSinceSelfInteraction = null,
                    msSinceLastAction = lastActionBefore?.let { (now - it.updatedAtMs).coerceAtLeast(0L) },
                    lastActionKind = lastActionBefore?.kind,
                    lastActionPkg = lastActionBefore?.packageName,
                )
            assertTrue(diag.sentinelAttached)
            controller.recordPauseDiagnostic(diag)

            val emitted = mutableListOf<String>()
            val markerAbsent =
                !File(ctx.cacheDir, TouchYieldDiagnosticsSink.OPT_IN_MARKER_FILE).exists()
            try {
                assertFalse(TouchYieldDiagnosticsSink.enabled)
                TouchYieldDiagnosticsSink.sink = { emitted.add(it) }
                if (markerAbsent) {
                    TouchYieldDiagnosticsSink.emit(ctx, diag)
                    assertTrue(emitted.isEmpty())
                }

                TouchYieldDiagnosticsSink.enabled = true
                TouchYieldDiagnosticsSink.emit(ctx, diag)
                assertEquals(1, emitted.size)
            } finally {
                TouchYieldDiagnosticsSink.resetForTest()
            }

            val jsonText = emitted.single()
            val forbiddenTokens =
                listOf(
                    "com.example",
                    "com.android",
                    "EditText",
                    "Button",
                    "ScrollView",
                    "eventPackage",
                    "windowChangePackage",
                    "lastActionPackage",
                    "sourceClassSimpleName",
                    "text",
                    "url",
                    "label",
                    "contentDescription",
                    "title",
                    "bounds",
                )
            for (tokenText in forbiddenTokens) {
                assertFalse("Unexpected leak token '$tokenText' in $jsonText", jsonText.contains(tokenText))
            }

            val json = JSONObject(jsonText)
            val keys = json.keys().asSequence().toSet()
            assertEquals(
                setOf(
                    "reason",
                    "interactionKind",
                    "eventType",
                    "eventOrigin",
                    "hasBounds",
                    "sentinelAttached",
                    "ledgerActiveCount",
                    "msSinceWindowChange",
                    "windowChangeOrigin",
                    "windowChangeRelation",
                    "msSinceResume",
                    "msSinceSelfInteraction",
                    "msSinceLastAction",
                    "lastActionKind",
                    "lastActionOrigin",
                    "lastActionRelation",
                    "scrollAxis",
                    "lastActionRegionRelation",
                    "sameWindowAsLastAction",
                ),
                keys,
            )
            assertEquals("user_interaction", json.getString("reason"))
            assertEquals("Click", json.getString("interactionKind"))
            assertEquals("other", json.getString("eventOrigin"))
            assertTrue(json.getBoolean("sentinelAttached"))
            assertEquals("none", json.getString("windowChangeOrigin"))
            assertEquals("none", json.getString("windowChangeRelation"))
            assertEquals("GlobalAction", json.getString("lastActionKind"))
            assertEquals("target", json.getString("lastActionOrigin"))
            assertEquals("different_from_event", json.getString("lastActionRelation"))
            assertEquals("none", json.getString("scrollAxis"))
            assertEquals("missing", json.getString("lastActionRegionRelation"))
            assertEquals("unknown", json.getString("sameWindowAsLastAction"))
            assertTrue(json.isNull("msSinceWindowChange"))
            assertTrue(json.isNull("msSinceSelfInteraction"))
        }

        assertEquals(0, controller.activeLedgerCount())
        assertTrue(controller.resume())
        assertTrue(sentinelAttached)
        assertNull(controller.lastPauseDiagnostic)
        controller.onSessionStopped()
        assertFalse(sentinelAttached)
        assertNull(controller.lastActionSnapshot())
    }
}
