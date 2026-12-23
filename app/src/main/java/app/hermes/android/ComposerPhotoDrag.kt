package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap

internal enum class PhotoDropTarget { Draft, Message }

/** Every point and both clipped target bounds are measured in the same Compose root. */
internal class ComposerPhotoDrag(
    private val enabled: () -> Boolean,
    private val onDrop: (RecentComposerPhoto, PhotoDropTarget) -> Unit,
) {
    var photo by mutableStateOf<RecentComposerPhoto?>(null)
        private set
    var thumbnail by mutableStateOf<ImageBitmap?>(null)
        private set
    var position by mutableStateOf(Offset.Zero)
        private set
    var sourceBounds by mutableStateOf(Rect.Zero)
        private set
    var visibleSourceBounds by mutableStateOf(Rect.Zero)
        private set
    private var liftPosition = Offset.Zero
    private var grab = Offset.Zero
    var messageBounds by mutableStateOf(Rect.Zero)
    var composerBounds by mutableStateOf(Rect.Zero)
    var canSend by mutableStateOf(true)
    val target by derivedStateOf { photo?.let { targetAt(position) } }

    private fun targetAt(point: Offset): PhotoDropTarget? =
        when {
            composerBounds.contains(point) -> PhotoDropTarget.Draft
            canSend && messageBounds.contains(point) -> PhotoDropTarget.Message
            else -> null
        }

    fun lift(
        photo: RecentComposerPhoto,
        pointInRoot: Offset,
        thumbnail: ImageBitmap? = null,
        sourceBounds: Rect = Rect.Zero,
        grabInRoot: Offset = pointInRoot,
        visibleSourceBounds: Rect = sourceBounds,
    ) {
        if (!enabled() || this.photo != null) return
        this.sourceBounds = sourceBounds
        this.visibleSourceBounds = visibleSourceBounds.intersect(sourceBounds)
        liftPosition = pointInRoot
        grab = grabInRoot - sourceBounds.topLeft
        position = pointInRoot
        this.thumbnail = thumbnail
        this.photo = photo
    }

    fun move(pointInRoot: Offset) {
        if (photo != null) position = pointInRoot
    }

    fun previewBounds(scale: Float): Rect {
        val topLeft = sourceBounds.topLeft + (position - liftPosition) + grab * (1f - scale)
        return Rect(topLeft, sourceBounds.size * scale)
    }

    fun drop(pointInRoot: Offset) {
        val held = photo ?: return
        val destination = targetAt(pointInRoot)
        cancel()
        if (destination != null && enabled()) onDrop(held, destination)
    }

    fun cancel() {
        photo = null
        thumbnail = null
    }
}

@Composable
internal fun rememberChatPhotoDrag(
    session: SessionState,
    dock: AttachmentDock,
    intake: AttachmentIntake,
    onSend: suspend (SessionState, ComposerAttachment) -> Boolean,
    attachmentNotice: String? = null,
): ComposerPhotoDrag {
    val open by rememberUpdatedState(dock.open)
    val send by rememberUpdatedState(onSend)
    val owner = intake.dropOwner(session)
    val review = remember(owner, intake, session.botProfile, session.hostedRoomKey, session.sessionId) { PhotoDropReview() }
    val drag =
        remember(review) {
            ComposerPhotoDrag({ open }) { photo, target ->
                if (owner != null && intake.owns(owner)) {
                    when (target) {
                        PhotoDropTarget.Draft -> intake.selectRecent(session, photo.uri)
                        PhotoDropTarget.Message ->
                            if (session.photoDropDelivery() != PhotoDropDelivery.Unavailable) {
                                intake.sendRecent(session, photo.uri, review, send)
                            }
                    }
                }
            }
        }
    val delivery = session.photoDropDelivery()
    SideEffect { drag.canSend = owner != null && delivery != PhotoDropDelivery.Unavailable }
    LaunchedEffect(drag, dock.open) { if (!dock.open) drag.cancel() }
    DisposableEffect(drag) {
        onDispose {
            drag.cancel()
            review.dispose()
        }
    }
    review.file?.let { DroppedPhotoPreview(session, intake, review, it, delivery, attachmentNotice) }
    return drag
}
