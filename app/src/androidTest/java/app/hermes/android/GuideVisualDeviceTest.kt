package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GuideVisualDeviceTest {
    @Test
    fun canvasLabelReturnsAUniqueTargetInOriginalPixels() {
        val image = Bitmap.createBitmap(452, 189, Bitmap.Config.ARGB_8888)
        try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = Paint.Align.CENTER
                textSize = 61f
            }
            val canvas = Canvas(image)
            canvas.drawColor(0xFFFCF8F0.toInt())
            paint.color = 0xFFCCDDF4.toInt()
            canvas.drawRoundRect(30f, 21f, 430f, 167f, 48f, 48f, paint)
            paint.color = 0xFF1B334A.toInt()
            canvas.drawText("规格", 230f, 115f, paint)
            val words = checkNotNull(runBlocking { image.readVisualLines() })
            val hit = checkNotNull(visualTapTarget(GuideVisualBox(130, 713, 582, 902), 230, 90, words))
            assertTrue(hit.label.sameGuideLabel("规格"))
            assertTrue(hit.bounds.width in 82..146)
            assertFalse(image.isRecycled)
        } finally {
            image.recycle()
        }
    }

    @Test
    fun bothKindsOfVirtualClickReachTheBubbleButFingerAndPenAlwaysTakeOver() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val events = mutableListOf<GuideVirtualTap?>()
        instrumentation.runOnMainSync {
            val overlay = AssistOverlayWindow(instrumentation.targetContext, true, {}) { events.add(it) }
            fun send(id: Int, tool: Int, time: Long) {
                val pointer = MotionEvent.PointerProperties().apply {
                    this.id = 0
                    toolType = tool
                }
                val event = MotionEvent.obtain(
                    time, time, MotionEvent.ACTION_OUTSIDE, 1, arrayOf(pointer),
                    arrayOf(MotionEvent.PointerCoords()), 0, 0, 1f, 1f, id, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
                )
                try {
                    overlay.root.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
            send(0, MotionEvent.TOOL_TYPE_UNKNOWN, 101L)
            send(-1, MotionEvent.TOOL_TYPE_UNKNOWN, 102L)
            send(0, MotionEvent.TOOL_TYPE_FINGER, 103L)
            send(-1, MotionEvent.TOOL_TYPE_STYLUS, 104L)
            send(12, MotionEvent.TOOL_TYPE_UNKNOWN, 105L)
        }
        assertEquals(
            listOf(
                GuideVirtualTap(GuideTapKind.Control, 101L),
                GuideVirtualTap(GuideTapKind.Gesture, 102L),
                null, null, null,
            ),
            events,
        )
    }
}
