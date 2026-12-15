package app.hermes.android

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

private class PictureOption(
    val slot: TranscriptSlot,
    val name: String,
    val round: Int,
    val source: TranscriptImage,
)

private fun ExcerptSelection.pictureOptions(lookup: TranscriptImageLookup?): List<PictureOption> {
    if (lookup == null) return emptyList()
    return buildList {
        rounds.forEachIndexed { n, round ->
            for (entry in round.messages) {
                entry.files.forEachIndexed { index, name ->
                    lookup(entry, index)?.let { add(PictureOption(TranscriptSlot(entry.key, index), name, n + 1, it)) }
                }
            }
        }
    }
}

@Composable
private fun PictureChoice(
    options: List<PictureOption>,
    checked: Set<TranscriptSlot>,
    onPick: (Set<TranscriptSlot>) -> Unit,
    close: () -> Unit,
) {
    var draft by remember { mutableStateOf(checked) }
    val ready = options.none { it.slot in draft && !it.source.available() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("选择图片") },
        text = {
            LazyColumn {
                itemsIndexed(options) { index, option ->
                    val selected = option.slot in draft
                    val available = option.source.available()
                    val enabled = available || selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(selected, enabled = enabled, role = Role.Checkbox) {
                                if (!it || option.source.available()) draft = if (it) draft + option.slot else draft - option.slot
                            }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ShareCheck(selected, enabled)
                        val local = option.source.thumbnailUri
                        if (available && local != null) {
                            val bitmap = rememberLocalPhotoPreview(local, 256)
                            Box(
                                Modifier
                                    .size(64.dp, 48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainer),
                            ) {
                                if (bitmap != null && option.source.available()) {
                                    Image(
                                        bitmap,
                                        contentDescription = null,
                                        modifier = Modifier.matchParentSize().testTag("excerpt-thumb-${option.round}-${index + 1}"),
                                    )
                                }
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            Text(option.name, fontSize = 14.sp)
                            val slot = "所选第 ${option.round} 轮 · 附件 ${option.slot.index + 1}"
                            Text(if (available) slot else "已不可用 · $slot", color = LocalPalette.current.ink2, fontSize = 12.sp)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = ready, onClick = { onPick(draft) }) { Text("确定") } },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

@Composable
internal fun ColumnScope.TranscriptPreview(
    selection: ExcerptSelection,
    flow: TranscriptShareState,
    photos: TranscriptImageLookup?,
    allowed: () -> Boolean,
) {
    val format = flow.format
    val pictures = format == TranscriptFormat.Picture
    val hide = flow.hideNames
    val excerpt = remember(selection, hide) { transcriptExcerpt(selection.title, selection.rounds, hide) }
    val options =
        remember(selection, pictures, photos != null) {
            if (pictures) selection.pictureOptions(photos) else emptyList()
        }
    var selected by remember(selection) { mutableStateOf(emptySet<TranscriptSlot>()) }
    var picking by remember { mutableStateOf(false) }
    val images = remember(options, selected) { options.filter { it.slot in selected }.associate { it.slot to it.source } }
    // Keep the preview above the thumb controls, even while changing format or preparing a new image.
    val controls: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = flow::back) { Text("返回勾选") }
            Row(
                Modifier.weight(1f, fill = false).heightIn(min = HandTarget)
                    .clip(CircleShape)
                    .toggleable(hide, role = Role.Checkbox) { flow.hideNames = it }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ShareCheck(hide)
                Text("隐藏标题和名称", fontSize = 14.sp, color = LocalPalette.current.ink)
            }
        }
        HermesSegmentedControl(
            TranscriptFormat.entries.map { it.label },
            format.ordinal,
            { flow.format = TranscriptFormat.entries[it] },
            Modifier.fillMaxWidth(),
        )
        if (options.isNotEmpty()) {
            TextButton(onClick = { picking = true }) { Text("选择图片") }
        }
        if (hide) Hint("正文与文件名保持原样，请检查其中的个人信息")
        if (excerpt.hasFiles && !pictures) Hint("仅分享文件名，不含原文件")
        if (pictures && excerpt.hasFiles) {
            Hint(
                when {
                    images.isNotEmpty() -> "已选 ${images.size} 张图片，其余附件仅列文件名"
                    options.isEmpty() -> "当前附件只能列出文件名"
                    else -> "未选择的图片仅列文件名"
                },
            )
        }
    }
    if (pictures && picking) {
        PictureChoice(options, selected, onPick = {
            selected = it
            picking = false
        }, close = { picking = false })
    }
    if (pictures && (selected.size != images.size || images.values.any { !it.available() })) {
        controls()
        Text("图片已不可用，请重新选择", color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { selected = emptySet() }) { Text("只保留文件名") }
        return
    }
    key(excerpt, format, images) {
        PreparePreview(excerpt, format, images, allowed, controls)
    }
}

@Composable
private fun Hint(message: String) {
    Text(message, Modifier.padding(vertical = 2.dp), fontSize = 12.sp, color = LocalPalette.current.ink2)
}

@Composable
private fun ColumnScope.PreparePreview(
    excerpt: TranscriptExcerpt,
    format: TranscriptFormat,
    images: Map<TranscriptSlot, TranscriptImage>,
    allowed: () -> Boolean,
    controls: @Composable () -> Unit,
) {
    val context = LocalContext.current
    var ready by remember { mutableStateOf<PreparedTranscript?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val permission by rememberUpdatedState(allowed)
    LaunchedEffect(retry) {
        failed = false
        var owner: PreparedTranscript? = null
        try {
            check(permission())
            withContext(Dispatchers.IO) { owner = prepareTranscript(context, excerpt, format, images) }
            check(permission())
            ready = checkNotNull(owner)
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            owner?.close()
        }
    }
    val result = ready
    if (result == null) {
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            if (failed) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (images.isEmpty()) "无法生成预览，请检查可用空间" else "图片无法读取，可重新选择或只保留文件名", color = LocalPalette.current.ink2)
                    TextButton(onClick = { retry++ }) { Text("重试") }
                }
            } else {
                CircularProgressIndicator()
            }
        }
        controls()
        return
    }
    if (result.text != null) {
        TranscriptTextReader(
            result.text,
            Modifier.weight(1f).fillMaxWidth().padding(top = 10.dp)
                .clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surface.copy(.88f)).padding(14.dp),
        )
        if (result.asFile) Hint("内容超过 64 KiB，将分享 .${format.extension} 文件")
    } else {
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            itemsIndexed(result.pages) { index, page ->
                SheetPreview(page, index, result.pages.size)
            }
        }
        if (result.pages.size > 1) Hint("共 ${result.pages.size} 张长图，分享多张图片，保存为 ZIP")
    }
    controls()
    TranscriptExportActions(result, allowed)
}

@Composable
private fun SheetPreview(
    page: TranscriptPage,
    index: Int,
    total: Int,
) {
    var bitmap by remember(page) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(page) { mutableStateOf(false) }
    LaunchedEffect(page) {
        bitmap =
            withContext(Dispatchers.IO) {
                BitmapFactory
                    .decodeFile(
                        page.file.path,
                        BitmapFactory.Options().apply { inSampleSize = if (total > 1) 2 else 1 },
                    )?.asImageBitmap()
            }
        failed = bitmap == null
    }
    val image = bitmap
    val area = Modifier.fillMaxWidth().aspectRatio(page.width.toFloat() / page.height).clip(RoundedCornerShape(12.dp))
    if (image == null) {
        Box(area.background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
            if (failed) Text("预览图片已失效") else CircularProgressIndicator()
        }
    } else {
        Image(image, "第 ${index + 1} 张，共 $total 张长图", area.testTag("excerpt-page-${index + 1}"))
    }
}
