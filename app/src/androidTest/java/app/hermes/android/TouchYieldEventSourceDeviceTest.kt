package app.hermes.android

import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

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
    fun appLaunchAndFocusSuppressScopedEchoesWhileClickAndOutsideTouchYieldImmediately() {
        val controller = TouchYieldController(ScreenActionLedger(clockMs = SystemClock::uptimeMillis))
        controller.onSessionStarted()

        val launchToken = controller.beginAction(ScreenActionKind.AppLaunch, "com.example.alpha")
        controller.finishAction(launchToken)

        withAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED, "com.example.alpha", "android.widget.ScrollView") { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertFalse(controller.onSemanticInteraction(kind, event.packageName?.toString()))
        }
        withAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, "com.example.alpha", "android.widget.EditText") { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertFalse(controller.onSemanticInteraction(kind, event.packageName?.toString()))
        }
        assertFalse(controller.isPaused)

        withAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_CLICKED, "com.example.alpha", "android.widget.Button") { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertTrue(controller.onSemanticInteraction(kind, event.packageName?.toString()))
        }
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        assertTrue(controller.resume())

        val launchToken2 = controller.beginAction(ScreenActionKind.AppLaunch, "com.example.alpha")
        controller.finishAction(launchToken2)
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        assertTrue(controller.resume())

        val focusBounds = TouchYieldBounds(20, 40, 320, 140)
        val focusToken = controller.beginAction(ScreenActionKind.Focus, "com.example.alpha", focusBounds)
        controller.finishAction(focusToken)
        withAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, "com.example.alpha", "android.widget.EditText") { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertFalse(controller.onSemanticInteraction(kind, event.packageName?.toString(), TouchYieldBounds(60, 60, 180, 120)))
        }
        withAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED, "com.example.alpha", "android.widget.ScrollView") { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertTrue(controller.onSemanticInteraction(kind, event.packageName?.toString(), TouchYieldBounds(500, 600, 900, 900)))
        }
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
    }

    @Test
    fun globalActionScrollEchoAndDiagnosticJsonStayMetadataOnlyOnApi34() {
        val controller = TouchYieldController(ScreenActionLedger(clockMs = SystemClock::uptimeMillis))
        controller.onSessionStarted()

        val globalToken = controller.beginAction(ScreenActionKind.GlobalAction, "com.example.alpha")
        controller.finishAction(globalToken)

        withAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED, "com.example.launcher", "android.view.ViewGroup") { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertFalse(controller.onSemanticInteraction(kind, event.packageName?.toString()))
        }
        assertFalse(controller.isPaused)

        withAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, "com.example.alpha", "android.widget.EditText") { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertTrue(controller.onSemanticInteraction(kind, event.packageName?.toString()))
        }
        assertEquals(GuidePauseReason.UserInteraction, controller.pauseReason)
        assertTrue(controller.resume())

        val globalToken2 = controller.beginAction(ScreenActionKind.GlobalAction, "com.example.alpha")
        controller.finishAction(globalToken2)
        assertTrue(controller.onOutsideTouch())
        assertEquals(GuidePauseReason.UserTouch, controller.pauseReason)
        assertTrue(controller.resume())

        val globalToken3 = controller.beginAction(ScreenActionKind.GlobalAction, "com.example.alpha")
        controller.finishAction(globalToken3)
        val now = SystemClock.uptimeMillis()
        val activeCountBefore = controller.activeLedgerCount()
        val lastActionBefore = controller.lastActionSnapshot()
        assertEquals(1, activeCountBefore)
        assertNotNull(lastActionBefore)
        assertEquals(ScreenActionKind.GlobalAction, lastActionBefore?.kind)

        withAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_CLICKED, "com.example.beta", "android.widget.Button") { event ->
            val kind = requireNotNull(semanticInteractionKindForEvent(event.eventType))
            assertTrue(controller.onSemanticInteraction(kind, event.packageName?.toString()))
            val diag =
                TouchYieldPauseDiagnostic(
                    reason = (controller.pauseReason ?: GuidePauseReason.UserInteraction).wireName,
                    interactionKind = kind.name,
                    eventType = event.eventType,
                    eventPackage = event.packageName?.toString()?.takeIf(String::isNotBlank),
                    sourceClassSimpleName =
                        event.className
                            ?.toString()
                            ?.substringAfterLast('.')
                            ?.takeIf(String::isNotBlank),
                    hasBounds = false,
                    sentinelAttached = false,
                    ledgerActiveCount = activeCountBefore,
                    msSinceWindowChange = null,
                    windowChangePackage = null,
                    msSinceResume = null,
                    msSinceSelfInteraction = null,
                    msSinceLastAction = lastActionBefore?.let { (now - it.updatedAtMs).coerceAtLeast(0L) },
                    lastActionKind = lastActionBefore?.kind?.name,
                    lastActionPackage = lastActionBefore?.packageName,
                )
            controller.recordPauseDiagnostic(diag)
            val jsonText = diag.toLogJson()
            Log.i("HermesTouchYield", jsonText)

            val json = JSONObject(jsonText)
            val keys = json.keys().asSequence().toSet()
            assertEquals(
                setOf(
                    "reason",
                    "interactionKind",
                    "eventType",
                    "eventPackage",
                    "sourceClassSimpleName",
                    "hasBounds",
                    "sentinelAttached",
                    "ledgerActiveCount",
                    "msSinceWindowChange",
                    "windowChangePackage",
                    "msSinceResume",
                    "msSinceSelfInteraction",
                    "msSinceLastAction",
                    "lastActionKind",
                    "lastActionPackage",
                ),
                keys,
            )
            assertFalse(keys.any { it in setOf("text", "url", "label", "contentDescription", "title", "bounds") })
            assertEquals("user_interaction", json.getString("reason"))
            assertEquals("Click", json.getString("interactionKind"))
            assertEquals("Button", json.getString("sourceClassSimpleName"))
            assertEquals("GlobalAction", json.getString("lastActionKind"))
            assertEquals("com.example.alpha", json.getString("lastActionPackage"))
            assertTrue(json.isNull("msSinceWindowChange"))
            assertTrue(json.isNull("msSinceSelfInteraction"))
        }

        assertEquals(0, controller.activeLedgerCount())
        assertTrue(controller.resume())
        assertNull(controller.lastPauseDiagnostic)
        controller.onSessionStopped()
        assertNull(controller.lastActionSnapshot())
    }
}
