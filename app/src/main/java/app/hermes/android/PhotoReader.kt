package app.hermes.android

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal val LocalPhotoPositions = staticCompositionLocalOf<PhotoPositions?> { null }
private val imageReads = Dispatchers.IO.limitedParallelism(2)

@Composable
internal fun LocalPhotoReader(
    uri: Uri,
    name: String,
    modifier: Modifier = Modifier,
    onLongPress: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val id = remember(uri) { phoneTextDigest("photo:$uri") }
    PhotoReader(id, name, modifier, Color.White, onLongPress) { PhotoPixels.local(context, uri) }
}

@Composable
internal fun PhotoReader(
    id: String,
    name: String,
    modifier: Modifier,
    label: Color,
    onLongPress: (() -> Unit)? = null,
    load: suspend () -> PhotoPixels,
) {
    key(id) {
        var failed by remember { mutableStateOf(false) }
        val source by produceState<PhotoStrips?>(null) {
            var owned: PhotoStrips? = null
            try {
                val pixels = load()
                withContext(imageReads) { owned = pixels.open() }
                value = owned
                // The decoder can outlive an in-flight tile read, but never the page.
                awaitCancellation()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failed = true
            } finally {
                owned?.let { withContext(NonCancellable + imageReads) { it.close() } }
            }
        }
        var window by remember { mutableStateOf(IntSize.Zero) }
        Box(
            modifier.clipToBounds().onSizeChanged {
                window = it
            },
            contentAlignment = Alignment.Center,
        ) {
            val picture = source
            if (picture != null && window.width > 0 && window.height > 0) {
                val positions = LocalPhotoPositions.current ?: remember { PhotoPositions() }
                PhotoCanvas(id, name, positions, picture, window, label, onLongPress)
            } else if (failed) {
                Text(
                    "暂时无法预览，请重新打开或重选原图",
                    color = label,
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                HermesShimmerBox(
                    modifier = Modifier.fillMaxSize(0.88f),
                    shape = RoundedCornerShape(16.dp),
                )
            }
        }
    }
}

@Composable
private fun PhotoCanvas(
    id: String,
    name: String,
    positions: PhotoPositions,
    source: PhotoStrips,
    window: IntSize,
    label: Color,
    onLongPress: (() -> Unit)?,
) {
    val size = source.size
    var position by remember(positions, id) {
        mutableStateOf(positions.get(id, longPhoto(size.width, size.height)))
    }
    val frame = PhotoFrame(size, window, position)

    fun change(
        focus: Offset,
        scale: Float,
        delta: Offset = Offset.Zero,
    ): Float {
        val before = PhotoFrame(size, window, position)
        position = before.transform(focus, scale, delta)
        positions.save(id, position)
        return PhotoFrame(size, window, position).top - before.top
    }
    val gestures = rememberTransformableState { point, zoom, pan, _ -> change(point, zoom, pan) }
    val scroll =
        rememberScrollableState { delta -> change(Offset.Unspecified, 1f, Offset(0f, delta)) }
    val accessibility =
        Modifier.semantics {
            contentDescription = name
            stateDescription = "缩放 ${(frame.zoom * 100).roundToInt()}%"
            if (frame.scrollRange > 0f) {
                verticalScrollAxisRange = ScrollAxisRange({ -frame.top }, { frame.scrollRange })
                scrollBy { _, y -> change(Offset.Unspecified, 1f, Offset(0f, -y)) != 0f }
            }
            customActions =
                buildList {
                    if (frame.zoom <
                        4f
                    ) {
                        add(
                            CustomAccessibilityAction("放大") {
                                change(Offset.Unspecified, 2f)
                                true
                            },
                        )
                    }
                    if (frame.zoom >
                        1f
                    ) {
                        add(
                            CustomAccessibilityAction("恢复大小") {
                                change(Offset.Unspecified, .25f)
                                true
                            },
                        )
                    }
                    if (frame.scrollRange > 0f) {
                        add(
                            CustomAccessibilityAction("回到图首") {
                                change(Offset.Unspecified, 1f, Offset(0f, frame.height))
                                true
                            },
                        )
                        add(
                            CustomAccessibilityAction("查看图尾") {
                                change(Offset.Unspecified, 1f, Offset(0f, -frame.height))
                                true
                            },
                        )
                    }
                    onLongPress?.let {
                        add(
                            CustomAccessibilityAction("图片操作") {
                                it()
                                true
                            },
                        )
                    }
                }
        }
    Box(
        Modifier
            .fillMaxSize()
            .testTag("photo-reader")
            .then(accessibility)
            .pointerInput(window, onLongPress != null) {
                detectTapGestures(
                    onLongPress = onLongPress?.let { action -> { _ -> action() } },
                    onDoubleTap = { point ->
                        change(
                            point,
                            if (position.zoom >
                                1f
                            ) {
                                .25f
                            } else {
                                2.5f
                            },
                        )
                    },
                )
            }.transformable(gestures, canPan = { position.zoom > 1f })
            .scrollable(
                scroll,
                Orientation.Vertical,
                enabled =
                    frame.scrollRange > 0f && position.zoom == 1f,
            ),
        contentAlignment = Alignment.Center,
    ) {
        for (index in frame.visibleStrips(source.stripHeight)) {
            key(index) { PhotoStrip(source, index, frame, label) }
        }
    }
}

@Composable
private fun PhotoStrip(
    source: PhotoStrips,
    index: Int,
    frame: PhotoFrame,
    label: Color,
) {
    var failed by remember { mutableStateOf(false) }
    val pixels by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null) {
        try {
            value = withContext(imageReads) { source.read(index).asImageBitmap() }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        }
    }
    val start = index * source.stripHeight
    val top = frame.y(start).roundToInt()
    val bottom = frame.y(minOf(start + source.stripHeight, source.size.height)).roundToInt()
    if (bottom <= 0 || top >= frame.window.height) return
    if (failed) Text("此处图片无法读取，请重新打开", color = label)
    val image = pixels ?: return
    Canvas(Modifier.fillMaxSize()) {
        drawImage(
            image,
            dstOffset = IntOffset(frame.left.roundToInt(), top),
            dstSize =
                IntSize(
                    frame.width.roundToInt().coerceAtLeast(1),
                    (bottom - top).coerceAtLeast(1),
                ),
            filterQuality = FilterQuality.Low,
        )
    }
}
