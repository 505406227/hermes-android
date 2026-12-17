package app.hermes.android

import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import androidx.annotation.RequiresApi
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** Only the held selection exists here. The owning question must close it when finished or cancelled. */
internal class GuideVisualFrame(
    internal val ticket: GuideVisualTickets.Ticket,
    internal val evidence: GuideVisualEvidence,
    internal val area: GuideVisualBox,
    val bitmap: Bitmap,
    internal val digest: String,
    internal val hits: List<GuideVisualHit>,
) : AutoCloseable {
    val bounds: Rect get() = area.rect()
    val packageName: String get() = evidence.owner.page.pkg
    val windowId: Int get() = evidence.owner.page.id
    internal val live: Boolean get() = !bitmap.isRecycled

    override fun close() {
        if (live) bitmap.recycle()
    }
}

/** One instance per active companion. All permission checks and dispatches stay on the main thread. */
internal class GuideVisual(
    private val service: PhoneAssistService,
    private val client: PhoneTaskControl,
    private val covered: (Rect) -> Boolean,
    private val allowed: () -> Boolean,
) {
    companion object {
        val available: Boolean get() = Build.VERSION.SDK_INT >= 34
    }

    private val tickets = GuideVisualTickets()
    private var nextCapture = 0L
    val available: Boolean
        get() = GuideVisual.available && capability(AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT)

    private fun capability(flag: Int): Boolean =
        runCatching { ((service.serviceInfo?.capabilities ?: 0) and flag) != 0 }.getOrDefault(false)

    // Android rejects another window shot within 333 ms. Wait before checking the target, never
    // retry an action, and never carry a selection over a switch during this wait.
    private suspend fun readyToCapture(ticket: GuideVisualTickets.Ticket): Boolean {
        val owner = service.visualOwner(client) ?: return false
        val wait = nextCapture - SystemClock.uptimeMillis()
        if (wait > 0L) delay(wait)
        return tickets.current(ticket) && service.visualOwner(client) == owner
    }

    private fun checkWindow(
        area: GuideVisualBox,
        target: Pair<Int, Int>? = null,
    ): GuideVisualEvidence? {
        if (Build.VERSION.SDK_INT < 34 || Looper.myLooper() != Looper.getMainLooper()) return null
        if (!area.valid || !allowed() || !available || covered(area.rect())) return null
        return service.visualEvidence(client, area, target)
    }

    // WindowManager can keep the picker or the moving bubble in its window list after removal.
    // Wait for a clear area before the first shot. A changed owner or a failed shot is final.
    private suspend fun firstEvidence(area: GuideVisualBox, ticket: GuideVisualTickets.Ticket): GuideVisualEvidence? {
        val owner = service.visualOwner(client) ?: return null
        repeat(5) { attempt ->
            if (attempt > 0) delay(140L)
            if (!tickets.current(ticket) || !allowed() || service.visualOwner(client) != owner) return null
            checkWindow(area)?.let { return it.takeIf { proof -> proof.owner == owner } }
        }
        return null
    }

    /** Only reuse OCR during this one selection, after hashing a freshly verified capture. */
    suspend fun capture(selection: Rect, previous: GuideVisualFrame? = null): GuideVisualFrame? {
        if (Build.VERSION.SDK_INT < 34 || Looper.myLooper() != Looper.getMainLooper()) return null
        val ticket = tickets.start()
        val area = selection.visualBox()
        var pending: Bitmap? = null
        try {
            currentCoroutineContext().ensureActive()
            if (!readyToCapture(ticket)) return null
            val initial = (if (previous == null) firstEvidence(area, ticket) else checkWindow(area)) ?: return null
            nextCapture = SystemClock.uptimeMillis() + 350L
            val image = service.selectedImage(initial, area) ?: return null
            pending = image
            if (!tickets.current(ticket) || checkWindow(area) != initial) return null
            val digest = image.visualDigest() ?: return null
            if (!tickets.current(ticket) || service.visualOwner(client) != initial.owner || !allowed()) return null
            val hits = previous?.takeIf {
                it.digest == digest && it.area == area && it.evidence.owner.page == initial.owner.page &&
                    it.evidence.geometry == initial.geometry
            }?.hits ?: image.readVisualLines() ?: return null
            if (!tickets.current(ticket) || checkWindow(area) != initial) return null
            currentCoroutineContext().ensureActive()
            return GuideVisualFrame(ticket, initial, area, image, digest, hits).also { pending = null }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            return null
        } finally {
            pending?.recycle()
        }
    }

    fun current(frame: GuideVisualFrame): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper() || !tickets.current(frame.ticket)) return false
        if (frame.live && checkWindow(frame.area) == frame.evidence) return true
        tickets.invalidate(frame.ticket)
        return false
    }

    private fun controllable(frame: GuideVisualFrame): Boolean =
        frame.live && tickets.current(frame.ticket) && allowed() &&
            capability(AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) &&
            service.permitsControl(client, PhoneStep.Open, frame.packageName, frame.windowId)

    /** x/y are local image pixels. An attempt consumes this selection even if dispatch is interrupted. */
    suspend fun tap(
        frame: GuideVisualFrame,
        x: Int,
        y: Int,
        explicit: Boolean,
    ): PhoneOutcome {
        if (Build.VERSION.SDK_INT < 34 || Looper.myLooper() != Looper.getMainLooper()) return PhoneOutcome.Stale
        var submitted = false
        try {
            val before = frame.evidence
            val now = service.visualOwner(client)?.page
            if (!tickets.take(frame.ticket, explicit, client.grant, before.owner.page, now)) return PhoneOutcome.Stale
            if (visualTapTarget(frame.area, x, y, frame.hits) == null) return PhoneOutcome.Stale
            val target = (frame.area.left + x) to (frame.area.top + y)
            fun ready() = controllable(frame) && checkWindow(frame.area, target) == before
            if (!readyToCapture(frame.ticket) || !ready()) return PhoneOutcome.Stale
            nextCapture = SystemClock.uptimeMillis() + 350L
            val fresh = service.selectedImage(before, frame.area) ?: return PhoneOutcome.Stale
            try {
                if (fresh.visualDigest() != frame.digest) return PhoneOutcome.Stale
            } finally {
                fresh.recycle()
            }
            currentCoroutineContext().ensureActive()
            if (!ready()) return PhoneOutcome.Stale
            submitted = true
            if (!dispatchOnce(target)) return PhoneOutcome.Unknown
            // Android confirms delivery of a gesture, not what the app did. Never repeat a gesture.
            return verifyNavigation(frame)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            return if (submitted) PhoneOutcome.Unknown else PhoneOutcome.Stale
        }
    }

    @RequiresApi(34)
    private suspend fun dispatchOnce(target: Pair<Int, Int>): Boolean {
        val gesture = guideTapGesture(target.first, target.second)
        return withTimeoutOrNull(2000L) {
            suspendCancellableCoroutine<Boolean> { waiting ->
                if (!waiting.isActive) return@suspendCancellableCoroutine
                val response = object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) {
                        if (waiting.isActive) waiting.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription) {
                        if (waiting.isActive) waiting.resume(false)
                    }
                }
                client.onTapDispatched(GuideTapKind.Gesture)
                if (!service.dispatchGesture(gesture, response, null)) waiting.resume(false)
            }
        } == true
    }

    /** Read only the foreground accessibility tree. Do not reuse pixels on a new page. */
    @RequiresApi(34)
    private suspend fun verifyNavigation(frame: GuideVisualFrame): PhoneOutcome {
        var previous: GuideVisualEvidence? = null
        repeat(NAVIGATION_READBACK_MS / 150) {
            delay(150L)
            if (!frame.live || !tickets.current(frame.ticket) || !client.handsOn) return PhoneOutcome.Unknown
            val page = service.visualOwner(client)?.page
            if (page != null && page.pkg != frame.packageName) return PhoneOutcome.Unknown
            // Focus may move between checking the owner and inspecting the window. Do not read
            // either tree until both agree. A real scope change cancels this selection outright.
            if (page == null || !service.permitsControl(client, PhoneStep.Open, page.pkg, page.id)) {
                previous = null
                return@repeat
            }
            val current = service.visualEvidence(client, null)
            if (current?.confirmsNavigationFrom(frame.evidence, previous) == true) return PhoneOutcome.Verified
            previous = current
        }
        return PhoneOutcome.Unknown
    }
}

@RequiresApi(30)
internal fun guideTapGesture(x: Int, y: Int): GestureDescription {
    // Android rounds each coordinate. Adding a half pixel could move the hit beyond the selection.
    val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
    return GestureDescription.Builder()
        .setDisplayId(Display.DEFAULT_DISPLAY)
        .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
        .build()
}
