package app.hermes.android

import android.graphics.BitmapFactory
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    val shown = draft

    fun ready() = shown.all { slot -> options.singleOrNull { it.slot == slot }?.source?.available() == true }
    val groupFiles = options.count { it.source.fromGroup && it.slot in draft }
    HermesConfirmDialog(
        title = stringResource(R.string.parity_share_choose_images),
        confirmLabel =
            if (groupFiles > 0) {
                stringResource(R.string.parity_share_read_group, groupFiles)
            } else {
                stringResource(R.string.parity_action_confirm)
            },
        cancelLabel = stringResource(R.string.parity_action_cancel),
        confirmEnabled = ready(),
        onConfirm = { if (draft == shown && ready()) onPick(shown) },
        onDismiss = close,
        body = {
            LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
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
                            val slot = stringResource(R.string.parity_share_slot, option.round, option.slot.index + 1)
                            Text(
                                if (!available) {
                                    stringResource(R.string.parity_share_unavailable_slot, slot)
                                } else if (option.source.fromGroup) {
                                    stringResource(R.string.parity_share_remote_slot, slot)
                                } else {
                                    slot
                                },
                                color = LocalPalette.current.ink2,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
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
    // Translate controls live. Keep the reviewed document stable until the next explicit preview.
    val locale = LocalHermesLocale.current
    val context = LocalContext.current
    val language = remember(selection) { locale }
    val strings =
        remember(selection) {
            TranscriptExcerptStrings.from(context.forHermesLocale(language).resources)
        }
    val excerpt = remember(selection, hide) { transcriptExcerpt(selection.title, selection.rounds, hide, language, strings) }
    val options =
        remember(selection, pictures, photos != null) {
            if (pictures) selection.pictureOptions(photos) else emptyList()
        }
    var selected by remember(selection) { mutableStateOf(emptySet<TranscriptSlot>()) }
    var picking by remember(selection, pictures, hide) { mutableStateOf(false) }
    val images = remember(options, selected) { options.filter { it.slot in selected }.associate { it.slot to it.source } }
    val groupFiles = images.values.count { it.fromGroup }
    var readRequested by remember(selection, pictures, hide) { mutableStateOf(false) }
    // A format or privacy change must not silently repeat a remote attachment read.
    val controls: @Composable () -> Unit = {
        FlowRow(
            Modifier.fillMaxWidth(),
            itemVerticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = flow::back) { Text(stringResource(R.string.parity_share_edit)) }
            Row(
                Modifier
                    .heightIn(min = HandTarget)
                    .clip(CircleShape)
                    .toggleable(hide, role = Role.Checkbox) { flow.hideNames = it }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ShareCheck(hide)
                Text(stringResource(R.string.parity_share_hide), fontSize = 14.sp, color = LocalPalette.current.ink)
            }
        }
        HermesSegmentedControl(
            TranscriptFormat.entries.map { stringResource(it.labelKey) },
            format.ordinal,
            { flow.format = TranscriptFormat.entries[it] },
            Modifier.fillMaxWidth(),
        )
        if (options.isNotEmpty()) {
            TextButton(onClick = { if (allowed()) picking = true }) {
                Text(stringResource(R.string.parity_share_choose_images))
            }
        }
        if (hide) Hint(stringResource(R.string.parity_share_check_private))
        if (excerpt.hasFiles && !pictures) Hint(stringResource(R.string.parity_share_filenames))
        if (pictures && excerpt.hasFiles) {
            Hint(
                when {
                    images.isNotEmpty() -> stringResource(R.string.parity_share_chosen_images, images.size)
                    options.isEmpty() -> stringResource(R.string.parity_share_only_names)
                    else -> stringResource(R.string.parity_share_skipped_images)
                },
            )
        }
    }
    if (pictures && picking) {
        PictureChoice(options, selected, onPick = {
            if (picking && allowed()) {
                selected = it
                readRequested = true
                picking = false
            }
        }, close = { picking = false })
    }
    if (pictures && (selected.size != images.size || images.values.any { !it.available() })) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(stringResource(R.string.parity_share_lost_image), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { selected = emptySet() }) { Text(stringResource(R.string.parity_share_names_only)) }
            controls()
        }
        return
    }
    if (groupFiles > 0 && !readRequested) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            TextButton(onClick = { if (allowed()) readRequested = true }) {
                Text(stringResource(R.string.parity_share_reload_group, groupFiles))
            }
            TextButton(onClick = { selected = emptySet() }) { Text(stringResource(R.string.parity_share_names_only)) }
            controls()
        }
        return
    }
    key(excerpt, format, images) {
        val shown = selected
        val permitted = { selected == shown && allowed() }
        PreparePreview(excerpt, format, images, permitted, controls) { selected = emptySet() }
    }
}

@Composable
private fun Hint(message: String) {
    Text(message, Modifier.padding(vertical = 2.dp), fontSize = 12.sp, color = LocalPalette.current.ink2)
}

@StringRes
private fun serviceIssueStringRes(issue: ServiceIssue): Int =
    when (issue) {
        ServiceIssue.OFFLINE -> R.string.parity_guide_offline
        ServiceIssue.APP_RESTRICTED -> R.string.parity_guide_app_restricted
        ServiceIssue.CAPTIVE_PORTAL -> R.string.parity_guide_captive_portal
        ServiceIssue.DNS -> R.string.parity_guide_dns
        ServiceIssue.CONNECTION -> R.string.parity_guide_connection
        ServiceIssue.TLS -> R.string.parity_guide_tls
        ServiceIssue.TIMEOUT -> R.string.parity_guide_timeout
        ServiceIssue.INTERRUPTED -> R.string.parity_guide_interrupted
        ServiceIssue.AUTHENTICATION -> R.string.parity_guide_authentication
        ServiceIssue.PERMISSION -> R.string.parity_guide_permission
        ServiceIssue.RATE_LIMITED -> R.string.parity_guide_rate_limited
        ServiceIssue.GATEWAY_STOPPED -> R.string.parity_guide_gateway_stopped
        ServiceIssue.SERVER -> R.string.parity_guide_server
        ServiceIssue.UNSUPPORTED -> R.string.parity_guide_unsupported
        ServiceIssue.REJECTED -> R.string.parity_guide_rejected
        ServiceIssue.INVALID_RESPONSE -> R.string.parity_guide_invalid_response
    }

@Composable
private fun ColumnScope.PreparePreview(
    excerpt: TranscriptExcerpt,
    format: TranscriptFormat,
    images: Map<TranscriptSlot, TranscriptImage>,
    allowed: () -> Boolean,
    controls: @Composable () -> Unit,
    withoutImages: () -> Unit,
) {
    val context = LocalContext.current
    var ready by remember { mutableStateOf<PreparedTranscript?>(null) }
    var issue by remember { mutableStateOf<Int?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    val permission by rememberUpdatedState(allowed)
    LaunchedEffect(retry) {
        issue = null
        var owner: PreparedTranscript? = null
        try {
            check(permission())
            withContext(Dispatchers.IO) { owner = prepareTranscript(context, excerpt, format, images) { permission() } }
            check(permission())
            ready = checkNotNull(owner)
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            issue = R.string.parity_share_interrupted
        } catch (failure: Exception) {
            issue =
                when {
                    failure is ServiceReadDeferred -> serviceIssueStringRes(failure.issue)
                    images.isEmpty() -> R.string.parity_share_storage
                    else -> R.string.parity_share_read_error
                }
        } finally {
            owner?.close()
        }
    }
    val result = ready
    when {
        result == null -> {
            val message = issue
            Box(
                Modifier.fillMaxWidth().weight(1f),
                contentAlignment = if (message != null) Alignment.Center else Alignment.TopCenter,
            ) {
                if (message != null) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(message), color = LocalPalette.current.ink2)
                        TextButton(onClick = { if (permission()) retry++ }) {
                            Text(stringResource(R.string.parity_action_retry))
                        }
                        if (images.isNotEmpty()) {
                            TextButton(
                                onClick = flowBack@{
                                    if (!permission()) return@flowBack
                                    withoutImages()
                                },
                            ) { Text(stringResource(R.string.parity_share_names_only)) }
                        }
                    }
                } else if (format == TranscriptFormat.Picture) {
                    HermesShimmerBox(
                        modifier = Modifier.fillMaxSize().padding(vertical = 10.dp),
                        shape = RoundedCornerShape(12.dp),
                    )
                } else {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        listOf(0.46f, 0.92f, 0.86f, 0.90f, 0.72f, 0.58f).forEach { fraction ->
                            HermesShimmerBox(
                                modifier = Modifier.fillMaxWidth(fraction).height(13.dp),
                                shape = RoundedCornerShape(6.dp),
                            )
                        }
                    }
                }
            }
        }
        result.text != null -> {
            TranscriptTextReader(
                result.text,
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(14.dp),
            )
        }
        else -> {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().padding(vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                itemsIndexed(result.pages) { index, page ->
                    SheetPreview(page, index, result.pages.size)
                }
            }
        }
    }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        controls()
        if (result != null) {
            if (result.text != null && result.asFile) Hint(stringResource(R.string.parity_share_long, format.extension))
            if (result.pages.size > 1) Hint(stringResource(R.string.parity_share_pages, result.pages.size))
            TranscriptExportActions(result, allowed)
        }
    }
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
    val area =
        Modifier
            .fillMaxWidth()
            .aspectRatio((page.width.toFloat() / page.height.coerceAtLeast(1)).coerceIn(0.25f, 4f))
            .clip(RoundedCornerShape(12.dp))
    if (image == null) {
        if (failed) {
            Box(area.background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.parity_share_page_lost))
            }
        } else {
            HermesShimmerBox(modifier = area, shape = RoundedCornerShape(12.dp))
        }
    } else {
        Image(
            image,
            stringResource(R.string.parity_share_page, index + 1, total),
            area.testTag("excerpt-page-${index + 1}"),
        )
    }
}
