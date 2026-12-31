package app.hermes.android

import android.net.Uri
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.delay

internal class PhotoRange(
    var last: Int,
    var pointer: Offset,
) {
    var atEdge by mutableStateOf(false)
}

internal fun Modifier.recentPhotoGestures(
    gesture: RecentPhotoGesture,
    enabled: Boolean,
    drag: ComposerPhotoDrag?,
    feedback: HapticFeedback,
    rtl: Boolean,
    thumbnail: (RecentComposerPhoto) -> ImageBitmap?,
): Modifier =
    pointerInput(gesture, enabled, drag, rtl) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val tile = gesture.hit(down.position) ?: return@awaitEachGesture
            val index = tile.index - PHOTO_GRID_PREFIX
            val photo = gesture.photos.getOrNull(index) ?: return@awaitEachGesture
            val layout = gesture.layout?.takeIf { it.isAttached } ?: return@awaitEachGesture
            val cell = gesture.tiles[photo.uri]?.takeIf { it.isAttached } ?: return@awaitEachGesture
            val mark = 48.dp.toPx()
            val local = cell.localPositionOf(layout, down.position)
            val checking = local.y < mark && if (rtl) local.x < mark else local.x >= cell.size.width - mark
            if (!checking && drag == null) return@awaitEachGesture
            val source = Rect(cell.localToRoot(Offset.Zero), cell.size.toSize())
            val visible = cell.boundsInRoot()
            val grab = layout.localToRoot(down.position)
            if (!visible.contains(grab)) return@awaitEachGesture
            val held = awaitStationaryPhotoPress(down) ?: return@awaitEachGesture
            if (!layout.isAttached) return@awaitEachGesture
            if (!checking && drag?.photo != null) return@awaitEachGesture
            var lifting = false
            try {
                feedback.performHapticFeedback(HapticFeedbackType.LongPress)
                if (checking) {
                    gesture.beginRange(index, held.position)
                } else {
                    drag?.lift(
                        photo,
                        layout.localToRoot(held.position),
                        thumbnail(photo),
                        sourceBounds = source,
                        grabInRoot = grab,
                        visibleSourceBounds = visible,
                    )
                    lifting = drag?.photo?.uri == photo.uri
                }
                // The same pointer continues to belong to this row when the lifted photo is
                // moved outside it. Consume UP before the thumbnail or checkbox can click.
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val interrupted = change.isConsumed || event.changes.any { it.id != down.id && it.pressed }
                    change.consume()
                    if (interrupted || !layout.isAttached) break
                    if (!change.pressed) {
                        if (lifting) {
                            lifting = false
                            drag?.drop(layout.localToRoot(change.position))
                        }
                        break
                    }
                    if (lifting) {
                        drag?.move(layout.localToRoot(change.position))
                    } else if (checking) {
                        gesture.moveRange(change.position)
                    }
                }
            } finally {
                gesture.range = null
                if (lifting && drag?.photo?.uri == photo.uri) drag.cancel()
            }
        }
    }

private suspend fun AwaitPointerEventScope.awaitStationaryPhotoPress(down: PointerInputChange): PointerInputChange? {
    var last = down
    val ended =
        withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.singleOrNull() ?: return@withTimeoutOrNull true
                if (change.id != down.id ||
                    !change.pressed ||
                    change.isConsumed ||
                    (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                ) {
                    return@withTimeoutOrNull true
                }
                last = change
                if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed && it.position != it.previousPosition }) {
                    return@withTimeoutOrNull true
                }
            }
        }
    return if (ended == null) last else null
}

internal class RecentPhotoGesture(
    val photos: List<RecentComposerPhoto>,
    private val list: LazyGridState,
    private val session: SessionState,
    private val intake: AttachmentIntake,
) {
    var layout: LayoutCoordinates? = null
    val tiles = mutableMapOf<Uri, LayoutCoordinates>()
    var range by mutableStateOf<PhotoRange?>(null)

    fun hit(point: Offset) =
        list.layoutInfo.visibleItemsInfo.firstOrNull { cell ->
            val photo = photos.getOrNull(cell.index - PHOTO_GRID_PREFIX) ?: return@firstOrNull false
            val listLayout = layout?.takeIf { it.isAttached } ?: return@firstOrNull false
            val tile = tiles[photo.uri]?.takeIf { it.isAttached } ?: return@firstOrNull false
            val local = tile.localPositionOf(listLayout, point)
            local.x >= 0f && local.x < tile.size.width && local.y >= 0f && local.y < tile.size.height
        }

    fun beginRange(
        index: Int,
        at: Offset,
    ) {
        range = PhotoRange(index - 1, at)
        moveRange(at)
    }

    fun moveRange(at: Offset) {
        val current = range ?: return
        val area = layout?.takeIf { it.isAttached }?.size
        if (area == null || at.y !in 0f..area.height.toFloat() || at.x !in 0f..area.width.toFloat()) {
            range = null
            return
        }
        current.pointer = at
        current.atEdge = at.y >= area.height * 7f / 8f
        selectThrough(current)
    }

    private fun selectThrough(current: PhotoRange) {
        val hit = hit(current.pointer) ?: return
        val index = minOf(hit.index - PHOTO_GRID_PREFIX, photos.lastIndex)
        while (current.last < index) {
            current.last++
            val uri = photos[current.last].uri
            if (intake.remainingPhotoSlots(session) > 0 || session.draftAttachments.any { it.sourceUri == uri.toString() }) {
                intake.selectRecent(session, uri)
            }
        }
    }

    suspend fun scrollEdge(
        current: PhotoRange,
        pixelsPerSecond: Float,
    ) {
        delay(220)
        list.scroll(MutatePriority.UserInput) {
            var lastFrame = withFrameNanos { it }
            while (range === current && current.atEdge && list.canScrollForward) {
                val frame = withFrameNanos { it }
                if (range !== current || !current.atEdge) break
                if (intake.remainingPhotoSlots(session) == 0) {
                    range = null
                    break
                }
                val seconds = (frame - lastFrame).coerceAtMost(48_000_000L) / 1_000_000_000f
                lastFrame = frame
                val used = scrollBy(pixelsPerSecond * seconds)
                selectThrough(current)
                if (used <= 0f) break
            }
        }
    }
}
