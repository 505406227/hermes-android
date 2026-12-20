package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private fun SafeLibraryArtifact.pictureSetKey() = Triple(profile, sessionId, group?.eventId ?: messageId?.toString() ?: id)

internal fun libraryRows(
    items: List<SafeLibraryArtifact>,
    grid: Boolean,
): List<List<SafeLibraryArtifact>> {
    val photos = items.filter { it.category == LibraryCategory.Images }.groupBy { it.pictureSetKey() }
    val batches =
        items.mapNotNull { item ->
            if (item.category != LibraryCategory.Images) {
                listOf(item)
            } else {
                photos.getValue(item.pictureSetKey()).takeIf { it.first().id == item.id }?.sortedBy { it.picture?.index }
            }
        }
    return if (grid) batches.flatten().map { listOf(it) } else batches
}

internal fun SafeLibraryArtifact.originLabel() = if (messageId != null || group != null) "回到原消息" else "回到原会话"

private fun dayLabel(
    millis: Long,
    today: LocalDate,
    zone: ZoneId,
): String {
    if (millis <= 0) return "更早"
    val date = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
    return when (date) {
        today -> "今天"
        today.minusDays(1) -> "昨天"
        else -> if (date.year == today.year) "${date.monthValue} 月 ${date.dayOfMonth} 日" else date.toString()
    }
}

@Composable
internal fun LibraryResults(
    rows: List<SafeLibraryArtifact>,
    grid: Boolean,
    documents: List<OfficeFile> = emptyList(),
    actions: LibraryActions,
    cache: LibraryPhotos,
    onOpen: (SafeLibraryArtifact) -> Unit,
    onDismiss: (SafeLibraryArtifact) -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val sections =
        remember(rows, grid, zone, today) {
            libraryRows(rows, grid).groupBy { dayLabel(it.first().timestampMs, today, zone) }
        }
    val state = rememberLazyGridState()
    LazyVerticalGrid(
        columns = if (grid) GridCells.Fixed(2) else GridCells.Adaptive(154.dp),
        modifier = modifier,
        state = state,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        for ((personal, files) in documents.groupBy { it.origin == null }) {
            item(key = "documents:$personal", span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    if (personal) "本机个人文件 · 早期文档，未关联 Bot" else "本机生成的文档",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            items(files, key = { "document:" + it.file.name }, span = { GridItemSpan(maxLineSpan) }) {
                OfficeFileRow(it, actions)
            }
        }
        sections.forEach { (day, batches) ->
            item(key = "day:$day", span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    day,
                    modifier = Modifier.padding(top = 10.dp, bottom = 6.dp),
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            items(
                batches,
                key = { it.first().id },
                span = { batch ->
                    val head = batch.first()
                    val wide = head.kind == LibraryArtifactKind.TABLE || head.category == LibraryCategory.Images && !grid
                    GridItemSpan(if (wide) maxLineSpan else 1)
                },
            ) { batch ->
                val head = batch.first()
                if (!actions.canRead(head)) return@items
                val card = if (head.category == LibraryCategory.Images) Modifier else
                    Modifier.clip(MaterialTheme.shapes.large).background(scheme.surfaceContainerLow)
                Column(card) {
                    if (head.category == LibraryCategory.Images) {
                        Row(
                            modifier = Modifier.fillMaxWidth(if (grid) 1f else batch.size.coerceAtMost(4) / 4f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (entry in batch.take(3)) {
                                key(entry.id) {
                                    LibraryActionTarget(
                                        entry,
                                        actions,
                                        onOpen,
                                        onDismiss,
                                        Modifier.weight(1f),
                                    ) {
                                        LibraryPicture(
                                            entry,
                                            cache,
                                            actions,
                                            Modifier
                                                .fillMaxWidth()
                                                .aspectRatio(1f)
                                                .clip(RoundedCornerShape(16.dp))
                                                .semantics { contentDescription = "查看${entry.title}" },
                                        )
                                    }
                                }
                            }
                            if (batch.size > 3) {
                                Box(
                                    modifier =
                                        Modifier
                                            .weight(1f)
                                            .aspectRatio(1f)
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(scheme.surfaceContainerHigh)
                                            .clickable { onOpen(batch[3]) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("+${batch.size - 3}", fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    } else {
                        LibraryActionTarget(head, actions, onOpen, onDismiss, Modifier.fillMaxWidth()) {
                            LibraryCover(head)
                        }
                    }
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = HandTarget)
                            .clickable(onClickLabel = head.originLabel()) { if (actions.canRead(head)) actions.jump(head) }
                            .padding(horizontal = if (head.category == LibraryCategory.Images) 0.dp else 13.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(
                            listOf(head.profile, head.sessionTitle).filter(String::isNotBlank).joinToString(" · "),
                            color = scheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryActionTarget(
    item: SafeLibraryArtifact,
    actions: LibraryActions,
    onOpen: (SafeLibraryArtifact) -> Unit,
    onDismiss: (SafeLibraryArtifact) -> Unit,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val pressSide = remember(item.id) { MenuPressSide() }
    var menu by remember(item.id) { mutableStateOf(false) }
    var sharing by remember(item.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    Box(
        modifier =
            modifier.then(pressSide.track()).combinedClickable(
                onClick = { if (actions.canRead(item)) onOpen(item) },
                onLongClick = { if (actions.canRead(item)) menu = true },
            ),
    ) {
        content()
        if (menu) PressedActionMenu(pressSide, { menu = false }) {
            ContextActionItem(
                if (item.kept) "取消保留" else "保留", if (item.kept) R.drawable.ic_unstar else R.drawable.ic_star,
                onClick = {
                    menu = false
                    if (item.manual) onDismiss(item) else actions.setKept(item, !item.kept)
                },
            )
            ContextActionItem(
                item.originLabel(), R.drawable.ic_comment,
                onClick = {
                    menu = false
                    actions.jump(item)
                },
            )
            val content = remember(item) { item.transferContent() }
            if (content != null && (content.text != null || actions.downloadable(item))) {
                val forward = actions.forward
                if (forward != null) {
                    ContextActionItem(
                        "发送到会话", R.drawable.ic_send,
                        onClick = {
                            menu = false
                            if (actions.canRead(item)) forward(item, content)
                        },
                    )
                }
                ContextActionItem(
                    "分享", R.drawable.ic_share,
                    enabled = !sharing,
                    onClick = {
                        menu = false
                        sharing = true
                        scope.launch {
                            try {
                                shareLibraryEntry(context, item, content, actions)
                            } finally {
                                sharing = false
                            }
                        }
                    },
                )
            }
            if (!item.manual) {
                ContextActionItem(
                    "从产物移除", R.drawable.ic_delete, destructive = true,
                    onClick = {
                        menu = false
                        onDismiss(item)
                    },
                )
            }
        }
    }
}
