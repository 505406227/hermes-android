package app.hermes.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.hermes.android.designsystem.HermesShimmerBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ScreenshotEditor(
    session: SessionState,
    item: ComposerAttachment,
    intake: AttachmentIntake,
    cancel: () -> Unit,
    saved: () -> Unit,
) {
    val p = LocalPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val marks = remember(item.id) { mutableStateListOf<ScreenshotMark>() }
    var tool by remember { mutableStateOf(ScreenshotTool.Oval) }
    var image by remember(item.id) { mutableStateOf<ImageBitmap?>(null) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    var saving by remember(item.id) { mutableStateOf(false) }
    LaunchedEffect(item.id) {
        image = withContext(Dispatchers.IO) { loadComposerPreview(context, intake.store.previewUri(item), 1440)?.asImageBitmap() }
        if (image == null) error = "无法读取这张图片"
    }
    Dialog(
        onDismissRequest = { if (!saving) cancel() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        DialogSystemBars(p.bg)
        Column(Modifier.fillMaxSize().background(p.bg).safeDrawingPadding()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = cancel, enabled = !saving) { Text("取消") }
                Text("标注截图", color = p.ink)
                TextButton(
                    enabled = marks.isNotEmpty() && !saving,
                    onClick = {
                        saving = true
                        scope.launch {
                            error = intake.markPhoto(session, item, marks.toList())
                            saving = false
                            if (error == null) saved()
                        }
                    },
                ) { Text(if (saving) "保存中…" else "保存到草稿") }
            }
            Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
                val bitmap = image
                if (bitmap == null && error != null) {
                    Text(error.orEmpty(), color = Color.White)
                } else if (bitmap == null) {
                    HermesShimmerBox(
                        modifier = Modifier.fillMaxSize(0.9f),
                        shape = RoundedCornerShape(16.dp),
                    )
                } else {
                    MarkableImage(bitmap, tool, marks, enabled = !saving, onDraw = marks::add)
                }
            }
            if (image != null && error != null) Text(error.orEmpty(), Modifier.padding(horizontal = 12.dp), color = p.accent)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (kind in ScreenshotTool.entries) {
                    FilterChip(selected = tool == kind, enabled = !saving, onClick = { tool = kind }, label = { Text(kind.label) })
                }
                TextButton(enabled = marks.isNotEmpty() && !saving, onClick = { marks.removeAt(marks.lastIndex) }) { Text("撤销") }
            }
        }
    }
}

@Composable
private fun MarkableImage(
    image: ImageBitmap,
    tool: ScreenshotTool,
    marks: List<ScreenshotMark>,
    enabled: Boolean,
    onDraw: (ScreenshotMark) -> Unit,
) {
    var drag by remember(tool, enabled) { mutableStateOf<ScreenshotMark?>(null) }
    Box(Modifier.aspectRatio(image.width.toFloat() / image.height)) {
        Image(image, "待标注截图", Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
        Canvas(
            Modifier
                .matchParentSize()
                .testTag("screenshot-markup")
                .pointerInput(tool, enabled) {
                    if (!enabled) return@pointerInput

                    fun normalized(point: Offset) =
                        Offset((point.x / size.width).coerceIn(0f, 1f), (point.y / size.height).coerceIn(0f, 1f))
                    awaitEachGesture {
                        val first = awaitFirstDown()
                        first.consume()
                        val start = normalized(first.position)
                        try {
                            do {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == first.id } ?: break
                                if (change.isConsumed) break
                                val mark = ScreenshotMark(tool, start, normalized(change.position))
                                drag = mark
                                change.consume()
                                if (!change.pressed && mark.start != mark.end) onDraw(mark)
                            } while (change.pressed)
                        } finally {
                            drag = null
                        }
                    }
                },
        ) {
            drawIntoCanvas { canvas ->
                marks.forEach { it.draw(canvas.nativeCanvas, size.width, size.height) }
                drag?.draw(canvas.nativeCanvas, size.width, size.height)
            }
        }
    }
}
