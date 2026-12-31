package app.hermes.android

import android.content.ContextWrapper
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TouchYieldDiagnosticsSinkTest {
    private fun sampleDiagnostic(): TouchYieldPauseDiagnostic =
        buildTouchYieldPauseDiagnostic(
            reason = GuidePauseReason.UserInteraction.wireName,
            interactionKind = SemanticInteractionKind.Scroll,
            eventType = AccessibilityEvent.TYPE_VIEW_SCROLLED,
            eventPkg = "com.example.other",
            selfPkg = "app.hermes.android.debug",
            targetPkg = "com.example.target",
            systemUiPackages = setOf("com.android.systemui"),
            imePackage = "com.example.ime",
            hasBounds = false,
            sentinelAttachedBefore = true,
            ledgerActiveCount = 0,
            msSinceWindowChange = null,
            windowChangePkg = null,
            msSinceResume = 250L,
            msSinceSelfInteraction = null,
            msSinceLastAction = null,
            lastActionKind = ScreenActionKind.AppLaunch,
            lastActionPkg = "com.example.target",
        )

    @Test
    fun touchYieldDiagnosticsSinkIsDefaultOffAndEmitsCategorizedJsonWhenEnabled() {
        val emitted = mutableListOf<String>()
        val diag = sampleDiagnostic()
        try {
            assertFalse(TouchYieldDiagnosticsSink.enabled)
            TouchYieldDiagnosticsSink.sink = { emitted.add(it) }

            TouchYieldDiagnosticsSink.emitForTest(diag)
            TouchYieldDiagnosticsSink.emitIfEnabled(markerEnabled = false, diag = diag)
            assertTrue(emitted.isEmpty())

            TouchYieldDiagnosticsSink.emitIfEnabled(markerEnabled = true, diag = diag)
            assertEquals(1, emitted.size)

            TouchYieldDiagnosticsSink.enabled = true
            TouchYieldDiagnosticsSink.emitForTest(diag)
            assertEquals(2, emitted.size)

            val payload = emitted.last()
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
                assertFalse("Unexpected leak token '$tokenText' in $payload", payload.contains(tokenText))
            }

            val json = JSONObject(payload)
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
                json.keys().asSequence().toSet(),
            )
            assertEquals("other", json.getString("eventOrigin"))
            assertEquals("none", json.getString("windowChangeOrigin"))
            assertEquals("none", json.getString("windowChangeRelation"))
            assertEquals("target", json.getString("lastActionOrigin"))
            assertEquals("different_from_event", json.getString("lastActionRelation"))
            assertEquals("unknown", json.getString("scrollAxis"))
            assertEquals("missing", json.getString("lastActionRegionRelation"))
            assertEquals("unknown", json.getString("sameWindowAsLastAction"))
            assertTrue(json.getBoolean("sentinelAttached"))
        } finally {
            TouchYieldDiagnosticsSink.resetForTest()
        }
        assertFalse(TouchYieldDiagnosticsSink.enabled)
        assertNull(TouchYieldDiagnosticsSink.sink)
    }

    @Test
    fun isEmulatorMarkerEnabledFailsClosedForNonDebugPackageAndJvmNullHardware() {
        val tempDir = Files.createTempDirectory("touch-yield-sink-test").toFile()
        val marker = File(tempDir, TouchYieldDiagnosticsSink.OPT_IN_MARKER_FILE)
        marker.writeText("1")
        val emitted = mutableListOf<String>()
        val diag = sampleDiagnostic()
        val nonDebugContext =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "app.hermes.android"

                override fun getCacheDir(): File = tempDir
            }
        val debugContext =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = DebugLoopbackTransport.DEBUG_PACKAGE_NAME

                override fun getCacheDir(): File = tempDir
            }
        try {
            TouchYieldDiagnosticsSink.sink = { emitted.add(it) }
            assertFalse(TouchYieldDiagnosticsSink.isEnabled(nonDebugContext))
            assertFalse(TouchYieldDiagnosticsSink.isEmulatorMarkerEnabled(nonDebugContext))
            TouchYieldDiagnosticsSink.emit(nonDebugContext, diag)
            assertFalse(TouchYieldDiagnosticsSink.isEnabled(debugContext))
            assertFalse(TouchYieldDiagnosticsSink.isEmulatorMarkerEnabled(debugContext))
            TouchYieldDiagnosticsSink.emit(debugContext, diag)
            assertTrue(emitted.isEmpty())

            TouchYieldDiagnosticsSink.enabled = true
            assertTrue(TouchYieldDiagnosticsSink.isEnabled(debugContext))
            TouchYieldDiagnosticsSink.emit(debugContext, diag)
            assertEquals(1, emitted.size)
        } finally {
            TouchYieldDiagnosticsSink.resetForTest()
            tempDir.deleteRecursively()
        }
    }
}
