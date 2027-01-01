package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.caverock.androidsvg.RenderOptions

internal typealias TranscriptImageLookup = (TranscriptEntry, Int) -> TranscriptImage?

internal class TranscriptShareState {
    var preview by mutableStateOf<ExcerptSelection?>(null)
        private set
    private var checkSources: (() -> Boolean)? = null

    fun review(
        selection: ExcerptSelection,
        current: () -> Boolean,
    ) {
        if (!current()) {
            changed = true
            return
        }
        checkSources = current
        preview = selection
    }

    fun matches(selection: ExcerptSelection) = preview === selection && checkSources?.invoke() == true

    var format by mutableStateOf(TranscriptFormat.Picture)
    var hideNames by mutableStateOf(false)
    var selected by mutableStateOf(emptyMap<String, TranscriptEntry>())
    var changed by mutableStateOf(false)

    // A tap can arrive after privacy or format changes and before the old preview leaves composition.
    fun outputFor(selection: ExcerptSelection): () -> Boolean {
        val displayedFormat = format
        val hidden = hideNames
        return { format == displayedFormat && hideNames == hidden && matches(selection) }
    }

    fun back() {
        preview = null
        checkSources = null
    }
}

internal data class ExcerptSelection(
    val title: String?,
    val rounds: List<TranscriptRound>,
) {
    override fun toString(): String = "ExcerptSelection(${rounds.size} rounds)"
}

/** Select individual rows in their original order, never a neighbour with matching text.
 * A changed or removed row requires a fresh tap, even if the server reuses its ID. */
internal fun selectedExcerpt(
    title: String,
    entries: List<TranscriptEntry>,
    chosen: Map<String, TranscriptEntry>,
    partial: Boolean,
): ExcerptSelection {
    val rounds =
        transcriptRounds(entries).mapNotNull { round ->
            val rows = round.messages.filter { chosen[it.key] == it }
            if (rows.isEmpty()) null else TranscriptRound(rows)
        }
    val opening = entries.firstOrNull()
    val heading = title.takeIf { !partial && opening != null && opening.mine && chosen[opening.key] == opening }
    return ExcerptSelection(heading, rounds)
}

internal class TranscriptPick(
    val entries: List<TranscriptEntry>,
    val flow: TranscriptShareState,
    val allowed: () -> Boolean,
    val sources: (ExcerptSelection) -> Boolean,
) {
    fun toggle(entry: TranscriptEntry) {
        if (!allowed() || flow.preview != null || entry !in entries) return
        flow.changed = false
        val selected = flow.selected
        flow.selected = if (selected[entry.key] == entry) selected - entry.key else selected + (entry.key to entry)
    }
}

@Composable
internal fun rememberTranscriptPick(
    entries: List<TranscriptEntry>,
    anchor: ShareAnchor?,
    allowed: () -> Boolean,
    sources: (ExcerptSelection) -> Boolean,
): TranscriptPick {
    // A title refresh can rebuild an equal anchor. Key the composition by value
    // so a refresh invalidates the preview without discarding the other checks.
    val flow =
        key(anchor) {
            remember {
                TranscriptShareState().apply {
                    val pressed =
                        entries.singleOrNull {
                            when (anchor) {
                                is ShareAnchor.Message -> it.row?.matches(anchor.row) == true
                                is ShareAnchor.Group -> it.groupEvent == anchor.event
                                null -> false
                            }
                        }
                    if (pressed != null) selected = mapOf(pressed.key to pressed)
                }
            }
        }
    val focus = LocalFocusManager.current
    LaunchedEffect(flow) { focus.clearFocus(force = true) }
    val entered = remember(flow) { allowed }
    return remember(entries, flow, allowed, sources) {
        TranscriptPick(entries, flow, { entered() && allowed() }, sources)
    }
}

/** The picker and export share one message model. No live turn, expandable tool or hidden action is composed here. */
@Composable
internal fun ShareMessageList(
    pick: TranscriptPick,
    first: ReadingRow?,
    modifier: Modifier,
) {
    if (!pick.allowed()) return
    val rows = pick.entries.asReversed()
    if (rows.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.parity_share_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val start =
        remember(pick.flow) {
            val selected = rows.indexOfFirst { it.key in pick.flow.selected }
            when {
                selected >= 0 -> selected
                first != null -> rows.indexOfFirst { it.row?.matches(first) == true }.coerceAtLeast(0)
                else -> 0
            }
        }
    val state = rememberLazyListState(start)
    LazyColumn(
        modifier = modifier.testTag("share-feed"),
        state = state,
        reverseLayout = true,
        contentPadding = PaddingValues(vertical = 10.dp, horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp, Alignment.Bottom),
    ) {
        items(rows, key = { it.key }) { entry -> ShareMessage(pick, entry) }
    }
}

@Composable
internal fun ShareCheck(
    checked: Boolean,
    enabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.size(22.dp).then(
            if (checked) {
                Modifier.background(
                    scheme.primary,
                    CircleShape,
                )
            } else {
                Modifier.border(1.5.dp, scheme.outline.copy(alpha = if (enabled) 1f else .45f), CircleShape)
            },
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) AppIcon(AppIconName.Check, size = 15.dp, tint = scheme.onPrimary)
    }
}

internal data class SharePickerDoc(
    val format: WebFormat,
    val source: String,
)

internal data class SharePickerDisplay(
    val text: String,
    val documents: List<SharePickerDoc>,
)

private val LEADING_BLANK_LINES_REGEX = Regex("""^(?:[ \t]*\r?\n)+""")

private fun trimBlankEdgesPreservingIndent(segment: String): String =
    segment
        .replaceFirst(LEADING_BLANK_LINES_REGEX, "")
        .trimEnd()

internal fun sharePickerDisplay(
    body: String,
    files: List<String>,
    mine: Boolean = false,
    anonymousFileIndices: Set<Int> = emptySet(),
    untitledAttachment: ((Int) -> String)? = null,
    attachmentLabel: (String) -> String,
): SharePickerDisplay {
    if (mine) {
        val literal =
            if (files.isEmpty()) {
                body
            } else {
                transcriptBody(body, files, attachmentLabel, anonymousFileIndices, untitledAttachment)
            }
        return SharePickerDisplay(literal, emptyList())
    }
    val docs = messageDocuments(body)
    if (docs.isEmpty()) {
        val flattened = flattenInlineMathOutsideCode(body)
        val fullText =
            if (files.isEmpty()) {
                flattened
            } else {
                transcriptBody(flattened, files, attachmentLabel, anonymousFileIndices, untitledAttachment)
            }
        return SharePickerDisplay(fullText, emptyList())
    }
    val proseParts = mutableListOf<String>()
    val pickerDocs = mutableListOf<SharePickerDoc>()
    var cursor = 0
    for (doc in docs) {
        if (doc.start > cursor) {
            val gap = trimBlankEdgesPreservingIndent(body.substring(cursor, doc.start))
            if (gap.isNotBlank()) proseParts += gap
        }
        val code = doc.revealed(body, doc.end)
        if (code.isNotBlank()) pickerDocs += SharePickerDoc(doc.format, code)
        cursor = maxOf(cursor, doc.end)
    }
    if (cursor < body.length) {
        val tail = trimBlankEdgesPreservingIndent(body.substring(cursor))
        if (tail.isNotBlank()) proseParts += tail
    }
    val prose = flattenInlineMathOutsideCode(proseParts.joinToString("\n\n"))
    val fullText =
        if (files.isEmpty()) {
            prose
        } else {
            transcriptBody(prose, files, attachmentLabel, anonymousFileIndices, untitledAttachment)
        }
    return SharePickerDisplay(fullText, pickerDocs)
}

@Composable
internal fun ShareMessage(
    pick: TranscriptPick,
    entry: TranscriptEntry,
) {
    val scheme = MaterialTheme.colorScheme
    val checked = pick.flow.selected[entry.key] == entry
    val shape = MaterialTheme.shapes.large
    val interactive = pick.flow.preview == null && pick.allowed()
    val locale = LocalHermesLocale.current
    val resources = LocalResources.current
    val speaker = entry.shareSpeaker(stringResource(R.string.parity_share_you))
    val rawBody = if (entry.body.isEmpty() && entry.files.isEmpty()) entry.text else entry.body
    val display =
        remember(entry, rawBody, resources, locale) {
            sharePickerDisplay(
                rawBody,
                entry.files,
                mine = entry.mine,
                anonymousFileIndices = entry.anonymousFileIndices,
                untitledAttachment = { resources.getString(R.string.transcript_untitled_attachment, it) },
            ) {
                resources.getString(R.string.parity_share_attachment, it)
            }
        }
    val text = display.text
    val first = remember(text) { transcriptTextRanges(text).firstOrNull() }
    val more = first != null && first.last < text.lastIndex
    var reading by remember(pick.flow, entry, interactive) { mutableStateOf(false) }
    val action =
        if (interactive) {
            Modifier
                .testTag("share-message")
                .toggleable(checked, role = Role.Checkbox) { pick.toggle(entry) }
        } else {
            Modifier.clearAndSetSemantics {}
        }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (checked) scheme.primaryContainer else scheme.surfaceContainerLow)
            .then(if (checked) Modifier.border(1.dp, scheme.primary, shape) else Modifier)
            .then(action)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ShareCheck(checked)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                speaker,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (entry.mine) scheme.primary else scheme.tertiary,
            )
            if (first != null) {
                Text(
                    text.substring(first),
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (more) 6 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (display.documents.isNotEmpty()) {
                val previewShape = RoundedCornerShape(10.dp)
                val docResources = androidx.compose.ui.platform.LocalResources.current
                display.documents.take(2).forEachIndexed { index, doc ->
                    val svg =
                        remember(doc.format, doc.source) {
                            if (doc.format == WebFormat.SVG) parseAssistantSvg(doc.source, darkInk = null) else null
                        }
                    val docLabel = TranscriptInk.documentLabel(docResources, doc.format)
                    if (svg != null) {
                        val ratio = remember(svg) { svg.aspectRatio().takeIf { it.isFinite() && it > 0f } ?: 1.6f }
                        BoxWithConstraints(
                            Modifier
                                .fillMaxWidth()
                                .clip(previewShape)
                                .background(Color.White, previewShape)
                                .border(1.dp, scheme.outlineVariant, previewShape)
                                .padding(8.dp)
                                .testTag("share-picker-svg-$index"),
                        ) {
                            val targetHeight = (maxWidth / ratio).coerceIn(56.dp, 128.dp)
                            val targetWidth = (targetHeight * ratio).coerceAtMost(maxWidth)
                            Column(
                                Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Canvas(
                                    Modifier
                                        .width(targetWidth)
                                        .height(targetHeight)
                                        .clipToBounds()
                                        .semantics { contentDescription = docLabel },
                                ) {
                                    drawIntoCanvas { canvas ->
                                        val native = canvas.nativeCanvas
                                        val rendered =
                                            TranscriptInk.renderDocument(native) {
                                                svg.renderToCanvas(
                                                    native,
                                                    RenderOptions.create().viewPort(0f, 0f, size.width, size.height),
                                                )
                                            }
                                        if (!rendered) {
                                            val label = TranscriptInk.documentFallbackLabel(docResources, WebFormat.SVG)
                                            val paint = TranscriptInk.font(28, TranscriptInk.secondary, weight = true)
                                            val tx = TranscriptInk.fallbackTextX(locale, size.width, paint.measureText(label), 12f)
                                            native.drawText(label, tx, size.height / 2f + 10f, paint)
                                        }
                                    }
                                }
                                Text(
                                    "SVG",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF475569),
                                    modifier =
                                        Modifier
                                            .align(Alignment.End)
                                            .testTag("share-picker-badge-$index")
                                            .clearAndSetSemantics {}
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(Color(0xFFF1F3F7))
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    } else {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(scheme.surfaceContainerHigh)
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                                .testTag("share-picker-doc-$index"),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                docLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                val extra = display.documents.size - 2
                if (extra > 0) {
                    Text(
                        "+$extra",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            if (more && interactive) {
                TextButton(onClick = {
                    if (pick.allowed() && pick.flow.preview == null) reading = true
                }) { Text(stringResource(R.string.parity_share_read_all)) }
            }
        }
    }
    if (reading && interactive && more) {
        Dialog(onDismissRequest = { reading = false }) {
            Surface(shape = shape) {
                Column(Modifier.fillMaxWidth().fillMaxHeight(.85f).padding(16.dp)) {
                    Text(speaker, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TranscriptTextReader(text, Modifier.weight(1f).fillMaxWidth().testTag("share-reader"))
                    TextButton(onClick = { reading = false }) { Text(stringResource(R.string.parity_action_close)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ShareSelectionBar(
    pick: TranscriptPick,
    title: String,
    partial: Boolean,
    photos: TranscriptImageLookup?,
    onCancel: () -> Unit,
) {
    val flow = pick.flow
    val selected = flow.selected
    val chosen = remember(pick.entries, title, selected, partial) { selectedExcerpt(title, pick.entries, selected, partial) }
    val count = chosen.rounds.sumOf { it.messages.size }
    val valid = pick.allowed()
    val shown = flow.preview
    val scheme = MaterialTheme.colorScheme
    BackHandler(enabled = LocalPaneBackEnabled.current) { if (shown != null) flow.back() else onCancel() }
    val reviewed = shown == null || flow.matches(shown)
    LaunchedEffect(valid, chosen, shown, reviewed) {
        if (!valid) {
            flow.selected = emptyMap()
            flow.back()
            onCancel()
        } else if (!reviewed || shown != null && chosen != shown || count != flow.selected.size) {
            flow.back()
            flow.changed = true
            flow.selected = chosen.rounds.flatMap { it.messages }.associateBy { it.key }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
        if (!valid) {
            Text(stringResource(R.string.parity_share_not_available), color = scheme.onSurfaceVariant)
            return@Column
        }
        if (shown != null) {
            Box(Modifier.heightIn(min = 48.dp))
            return@Column
        }
        if (partial) {
            Text(
                stringResource(R.string.parity_share_loaded_only),
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (flow.changed) {
            Text(
                stringResource(R.string.parity_share_changed),
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        FlowRow(
            Modifier.fillMaxWidth().testTag("share-selection"),
            itemVerticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.parity_action_cancel)) }
            Text(
                if (count == 0) {
                    stringResource(R.string.parity_share_choose)
                } else {
                    stringResource(R.string.parity_share_count, count)
                },
                style = MaterialTheme.typography.titleSmall,
            )
            HermesButton(
                text = stringResource(R.string.parity_share_preview),
                modifier = Modifier.testTag("share-submit"),
                enabled = count > 0 && count == flow.selected.size,
                onClick = {
                    if (pick.allowed() && flow.preview == null && flow.selected == selected && count > 0 && count == selected.size) {
                        flow.changed = false
                        flow.review(chosen) { pick.allowed() && pick.sources(chosen) }
                    }
                },
            )
        }
    }
    if (valid && reviewed && shown != null && shown == chosen && count > 0 && count == flow.selected.size) {
        Dialog(onDismissRequest = flow::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Column(
                Modifier
                    .padding(horizontal = 15.dp, vertical = 10.dp)
                    .widthIn(max = 480.dp)
                    .fillMaxWidth()
                    .fillMaxHeight(.84f)
                    .testTag("transcript-tool")
                    .matteTonalSurface(
                        shape =
                            androidx.compose.foundation.shape
                                .RoundedCornerShape(28.dp),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        elevation = 16.dp,
                    ).clip(
                        androidx.compose.foundation.shape
                            .RoundedCornerShape(28.dp),
                    ).padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                val approved = flow.outputFor(shown)
                TranscriptPreview(shown, flow, photos) { pick.allowed() && approved() }
            }
        }
    }
}

internal fun buildTranscriptSharing(
    transcriptAvailable: Boolean,
    minimal: Boolean,
    mayRead: Boolean,
    uiAuth: Int,
    state: ChatState,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    api: Api,
    groups: HostedGroups,
    taskAccess: TaskAccess,
    accountLibrary: AccountLibrary,
    sprint: SprintWorkspaceController,
    transcriptTools: TranscriptToolController,
    historyLoader: SessionHistoryLoader,
    access: RootSessionAccessPolicy,
): TranscriptSharing? {
    if (!transcriptAvailable || minimal) return null
    val librarySessionId = session.historySessionId
    val libraryProfile = session.botProfile
    val historyEpoch = session.historyEpoch
    val roomRead = currentRoom?.let(groups::captureRoomRead)
    val groupGrant = currentRoom?.let { api.nativeGateway.phoneProfileAccess(it.profile) }
    val privateRows = session.displayHistory
    val groupRows = currentRoom?.let { groups.history(it).events }.orEmpty()
    val owner = if (currentRoom == null) taskAccess.locate(session) else null

    fun allowed(): Boolean =
        state.logged &&
            uiAuth == state.authGeneration &&
            state.current === session &&
            historyEpoch == session.historyEpoch &&
            librarySessionId == session.historySessionId &&
            libraryProfile == session.botProfile &&
            access.canDisplayProfile(libraryProfile) &&
            !access.isSessionDenied(session) &&
            (currentRoom != null || !historyLoader.crossesForkBoundary(session)) &&
            if (currentRoom == null) {
                session.hostedRoomKey == null && taskAccess.resolve(owner) === session
            } else {
                currentRoom.key == session.hostedRoomKey &&
                    roomRead?.invoke() == true &&
                    groupGrant?.current == true
            }

    return TranscriptSharing(
        allowed = ::allowed,
        sources = { excerpt ->
            allowed() &&
                if (currentRoom == null) {
                    excerpt.samePrivateSources(privateRows, session.displayHistory)
                } else {
                    excerpt.sameGroupSources(groupRows, groups.history(currentRoom).events)
                }
        },
        keep =
            if (currentRoom == null &&
                mayRead &&
                allowed() &&
                libraryProfile != null &&
                librarySessionId != null &&
                !session.directoryLegacy &&
                !session.showingPreview
            ) {
                { message, body, image ->
                    if (allowed() &&
                        session.displayedOriginal(message) != null &&
                        accountLibrary.keep(
                            libraryProfile,
                            librarySessionId,
                            session,
                            message,
                            body,
                            image,
                        )
                    ) {
                        state.hint =
                            if (image == null && body.length > MAX_LIBRARY_PAYLOAD_CHARS) {
                                "内容较长。已将摘要保留到成果。"
                            } else {
                                "已保留到成果"
                            }
                    } else if (state.current === session && uiAuth == state.authGeneration) {
                        state.hint = "未能保留。请核对原消息和本机文件。"
                    }
                }
            } else {
                null
            },
        photos = { entry, index ->
            if (!allowed()) {
                null
            } else {
                accountLibrary.transcriptImage(
                    session,
                    currentRoom,
                    entry,
                    index,
                    ::allowed,
                ) {
                    sprint.messageAttachmentsFor(session, it)
                }
            }
        },
        open =
            if (mayRead && allowed()) {
                { origin ->
                    if (allowed()) {
                        transcriptTools.openShare(origin)
                    }
                }
            } else {
                null
            },
    )
}
