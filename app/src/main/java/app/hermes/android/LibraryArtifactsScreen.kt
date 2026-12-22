package app.hermes.android

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val UNIX_HOST_PATH_REGEX =
    Regex("""(?:^|[\s"'(\[:=])/(?:Users|home|root|etc|var|tmp|opt|usr|proc|sys|Volumes|private|mnt|srv|workspace)/[^\s"'<>]+""")

private val WINDOWS_HOST_PATH_REGEX =
    Regex("""(?:^|[\s"'(\[:=])[A-Za-z]:\\[^\s"'<>]+|(?:^|[\s"'(\[:=])[A-Za-z]:/[^\s"'<>]+""")

private val UNC_HOST_PATH_REGEX = Regex("""(?:^|[\s"'(\[:=])\\\\[A-Za-z0-9_.-]+\\[^\s"'<>]+""")

private val FORBIDDEN_SCHEME_OR_ENDPOINT_REGEX =
    Regex("""(?:file://|MEDIA:)""", RegexOption.IGNORE_CASE)

/**
 * Red-line check: returns true if [text] appears to contain a host filesystem path,
 * `file://` URI, or `MEDIA:` token. Authenticated `/api/files` & `/api/fs` HTTPS URLs
 * are allowed for the Workspace File Browser & artifact discovery.
 */
internal fun containsForbiddenHostPath(text: String): Boolean {
    if (text.isBlank()) return false
    return FORBIDDEN_SCHEME_OR_ENDPOINT_REGEX.containsMatchIn(text) ||
        UNIX_HOST_PATH_REGEX.containsMatchIn(text) ||
        WINDOWS_HOST_PATH_REGEX.containsMatchIn(text) ||
        UNC_HOST_PATH_REGEX.containsMatchIn(text)
}

internal fun safeLibraryHttpsUrl(raw: String?): String? = raw?.let(::isSafeLibraryHttpsUrl)?.takeUnless(::containsForbiddenHostPath)

/**
 * Sanitizes a library artifact before UI display or export.
 * Rejects any item exposing host filesystem paths or non-HTTPS links.
 */
internal fun sanitizeLibraryArtifactForDisplay(artifact: SafeLibraryArtifact): SafeLibraryArtifact? {
    if (containsForbiddenHostPath(artifact.title) ||
        containsForbiddenHostPath(artifact.subtitle) ||
        containsForbiddenHostPath(artifact.sessionTitle)
    ) {
        return null
    }
    if (containsForbiddenHostPath(artifact.payloadText)) {
        return null
    }
    if (artifact.kind == LibraryArtifactKind.ATTACHMENT &&
        artifact.payloadText.startsWith("delivery:") &&
        artifact.deliveryReference() == null
    ) {
        return null
    }
    val safeUrl = artifact.safeHttpsUrl?.let(::safeLibraryHttpsUrl)
    if (artifact.kind == LibraryArtifactKind.LINK && safeUrl == null) {
        return null
    }
    if (artifact.safeHttpsUrl != null && safeUrl == null) {
        return null
    }
    val cleanedSessionTitle = sanitizeFreeTextHostPaths(artifact.sessionTitle).trim()
    if (containsForbiddenHostPath(cleanedSessionTitle)) {
        return null
    }
    return artifact.copy(
        title = artifact.title.trim().ifEmpty { artifact.kind.label },
        subtitle = artifact.subtitle.trim(),
        sessionTitle = cleanedSessionTitle,
        safeHttpsUrl = safeUrl,
    )
}

internal fun isMermaidLibraryArtifact(artifact: SafeLibraryArtifact): Boolean {
    if (artifact.previewOnly || artifact.kind != LibraryArtifactKind.DIAGRAM) return false
    return parseMermaidDiagram(artifact.payloadText) is MermaidParseResult.Parsed
}

internal fun isSvgLibraryArtifact(artifact: SafeLibraryArtifact): Boolean {
    if (artifact.previewOnly || artifact.kind != LibraryArtifactKind.DIAGRAM) return false
    val payload = artifact.payloadText
    return payload.length <= SVG_MAX_CHARS && "<svg" in payload.lowercase() && !containsForbiddenHostPath(payload)
}

/**
 * Exports a table artifact to UTF-8 BOM CSV with spreadsheet formula-injection neutralization.
 * Returns null if the payload is empty, invalid, or contains forbidden host file paths.
 */
internal fun exportLibraryTableCsv(artifact: SafeLibraryArtifact): String? = libraryTable(artifact)?.toCsv()

internal fun sanitizeExportFileName(
    rawTitle: String,
    extension: String,
    fallbackBase: String,
): String {
    val clean =
        rawTitle
            .trim()
            .replace(Regex("""[\\/:*?"<>|\r\n]+"""), "_")
            .trim('_', '.', ' ')
            .take(40)
            .ifEmpty { fallbackBase }
    return "$clean.$extension"
}

@Composable
internal fun LibraryArtifactsScreen(
    artifacts: List<SafeLibraryArtifact>,
    actions: LibraryActions,
    isSplitPane: Boolean = false,
    onBack: () -> Unit = {},
    onOpenExternalUrl: ((String) -> Unit)? = null,
    initialArtifactId: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val p = LocalPalette.current
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    var selectedKind by rememberSaveable { mutableStateOf(LibraryCategory.All) }
    var keptOnly by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var previewId by rememberSaveable(initialArtifactId) { mutableStateOf(initialArtifactId) }
    var removed by remember(actions.owner) { mutableStateOf<SafeLibraryArtifact?>(null) }
    val photos = remember(actions.owner) { LibraryPhotos() }
    LaunchedEffect(artifacts) {
        photos.retain(artifacts.mapTo(mutableSetOf()) { it.id })
        if (previewId != null && artifacts.none { it.id == previewId }) previewId = null
    }
    LaunchedEffect(removed) {
        if (removed != null) {
            delay(7_000)
            removed = null
        }
    }

    val openUrl: (String) -> Unit =
        remember(onOpenExternalUrl, uriHandler, context) {
            onOpenExternalUrl ?: { url ->
                try {
                    uriHandler.openUri(url)
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show()
                } catch (_: IllegalArgumentException) {
                    Toast.makeText(context, "链接无效", Toast.LENGTH_SHORT).show()
                }
            }
        }

    val safeAll = remember(artifacts) { artifacts.mapNotNull(::sanitizeLibraryArtifactForDisplay) }
    val documents = phoneOfficeLibrary(actions)
    val shownDocuments = remember(documents, selectedKind, searchQuery, keptOnly) {
        if (keptOnly || selectedKind !in setOf(LibraryCategory.All, LibraryCategory.Files)) emptyList()
        else documents.filter { it.name.contains(searchQuery.trim(), ignoreCase = true) }
    }
    val categories = remember(safeAll, selectedKind, documents) {
        val original = libraryCategories(safeAll, selectedKind)
        if (documents.isEmpty()) original else (original + LibraryCategory.Files).distinct().sortedBy { it.ordinal }
    }
    val filtered =
        remember(safeAll, selectedKind, searchQuery, keptOnly, shownDocuments) {
            val results = filterLibraryArtifacts(safeAll, selectedKind, searchQuery, keptOnly)
            if (results.isEmpty() && shownDocuments.isEmpty() && searchQuery.isBlank() &&
                selectedKind == LibraryCategory.All && !keptOnly
            ) {
                // If the only results are links, show them instead of teaching the user to change tabs.
                filterLibraryArtifacts(safeAll, LibraryCategory.Links)
            } else {
                results
            }
        }

    val rootModifier =
        if (isSplitPane) {
            Modifier
                .fillMaxSize()
                .background(scheme.surface)
        } else {
            Modifier
                .fillMaxSize()
                .background(scheme.surface)
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding()
        }

    Column(modifier = rootModifier.readingWallpaper(WallArea.Workbench)) {
        if (!isSplitPane) {
            HermesPageTopBar(title = "产物", onBack = onBack)
        }

        // Compact search bar (>= 16dp horizontal safe edge)
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .heightIn(min = 40.dp)
                    .clip(CircleShape)
                    .background(scheme.surfaceContainerLow, CircleShape)
                    .padding(start = 14.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_session_search),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = scheme.onSurfaceVariant,
            )
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (searchQuery.isEmpty()) {
                    Text(
                        text = "搜索产物或会话",
                        color = scheme.onSurfaceVariant,
                        fontSize = 13.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    textStyle = TextStyle(color = scheme.onSurface, fontSize = 13.5.sp),
                    cursorBrush = SolidColor(scheme.primary),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = "搜索产物" },
                )
            }
            if (searchQuery.isNotEmpty()) {
                HermesIconButton(
                    icon = AppIconName.Close,
                    contentDescription = "清空搜索",
                    compact = true,
                    onClick = { searchQuery = "" },
                )
            }
        }

        if (categories.size > 1 || keptOnly || safeAll.any { it.kept }) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (categories.size > 1) {
                    categories.forEach { kind ->
                        HermesFilterChip(
                            label = kind.label,
                            selected = selectedKind == kind,
                            onClick = { selectedKind = kind },
                        )
                    }
                }
                if (keptOnly || safeAll.any { it.kept }) {
                    HermesFilterChip(
                        label = "已保留",
                        selected = keptOnly,
                        onClick = { keptOnly = !keptOnly },
                    )
                }
            }
        }

        Spacer(Modifier.height(4.dp))

        removed?.let { entry ->
            Row(
                Modifier.fillMaxWidth().background(scheme.surfaceContainerLow).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("已从产物移除", Modifier.weight(1f), fontSize = 13.sp)
                TextButton(onClick = {
                    if (!actions.undo(entry)) Toast.makeText(context, "来源已不可访问", Toast.LENGTH_SHORT).show()
                    removed = null
                }) { Text("撤销") }
            }
        }
        if (filtered.isEmpty() && shownDocuments.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                WorkbenchEmpty(
                    label = when {
                        searchQuery.isBlank() && selectedKind == LibraryCategory.All && !keptOnly -> "暂无产物"
                        else -> "没有匹配的产物"
                    },
                    schedule = false,
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                )
            }
        } else {
            key(selectedKind, searchQuery, keptOnly) {
                LibraryResults(
                    rows = filtered,
                    documents = shownDocuments,
                    grid = selectedKind == LibraryCategory.Images,
                    actions = actions,
                    cache = photos,
                    onOpen = { previewId = it.id },
                    onDismiss = { if (actions.dismiss(it)) removed = it },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
        }
    }

    val selected = safeAll.singleOrNull { it.id == previewId }
    if (selected != null && actions.canRead(selected)) {
        val images = filtered.filter { it.category == LibraryCategory.Images }
        val gallery =
            if (selected in images) {
                val albums = libraryRows(images, grid = false)
                if (selectedKind == LibraryCategory.Images) albums.flatten() else albums.first { selected in it }
            } else {
                listOf(selected)
            }
        key(selected.id) {
            LibraryArtifactPreviewSheet(
                p = p,
                pages = gallery,
                initialPage = gallery.indexOf(selected),
                cache = photos,
                actions = actions,
                onJumpToSession = {
                    previewId = null
                    actions.jump(it)
                },
                onOpenExternalUrl = openUrl,
                onDismiss = {
                    previewId = null
                    if (initialArtifactId != null) onBack()
                },
            )
        }
    } else if (previewId != null) {
        LaunchedEffect(previewId) { previewId = null }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryArtifactPreviewSheet(
    p: Palette,
    pages: List<SafeLibraryArtifact>,
    initialPage: Int,
    cache: LibraryPhotos,
    actions: LibraryActions,
    onJumpToSession: (SafeLibraryArtifact) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val pager = rememberPagerState(initialPage = initialPage) { pages.size }
    val artifact = pages.getOrNull(pager.currentPage) ?: return
    if (!actions.canRead(artifact)) return
    val reference = artifact.deliveryReference()
    val large = reference?.large == true
    val streamSave = large || reference?.media == true
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val darkInk = if (p.bg.luminance() < 0.5f) "#%06X".format(p.ink.toArgb() and 0xFFFFFF) else null

    val mermaidParsed =
        remember(artifact.id, artifact.payloadText) {
            if (!artifact.previewOnly && artifact.kind == LibraryArtifactKind.DIAGRAM) {
                (parseMermaidDiagram(artifact.payloadText) as? MermaidParseResult.Parsed)?.diagram
            } else {
                null
            }
        }
    val svgParsed =
        remember(artifact.id, artifact.payloadText, darkInk) {
            if (isSvgLibraryArtifact(artifact)) {
                parseAssistantSvg(sanitizeLibrarySvgPayload(artifact.payloadText), darkInk)
            } else {
                null
            }
        }
    val table = remember(artifact) { libraryTable(artifact) }
    val csvData = remember(table) { table?.toCsv() }
    val safeUrl = remember(artifact.safeHttpsUrl) { safeLibraryHttpsUrl(artifact.safeHttpsUrl) }
    val save =
        rememberDeliverySaver(
            owner =
                if (reference != null && !streamSave) {
                    "${actions.owner}:delivery:${artifact.id}:${artifact.messageId}"
                } else {
                    "${actions.owner}:${artifact.id}:${artifact.messageId}"
                },
            allowed = { actions.canRead(artifact) },
            capture = { actions.capture(artifact.profile, artifact.sessionId) },
            recheck = {
                if (artifact.deliveryReference() != null) {
                    val client = checkNotNull(actions.deliveries)
                    client.source(artifact, client.lease(artifact) { actions.canRead(artifact) })
                }
            },
        ) { message ->
            if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Summary header (compact, no top bar or X)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = artifact.title,
                    color = scheme.onSurface,
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta =
                    buildString {
                        append(artifact.kind.label)
                        if (artifact.sessionTitle.isNotBlank()) {
                            append(" · ")
                            append(artifact.sessionTitle)
                        }
                    }
                Text(
                    text = meta,
                    color = scheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Artifact content preview
            when {
                mermaidParsed != null -> {
                    MermaidDiagramCard(p = p, diagram = mermaidParsed, rawCode = artifact.payloadText)
                }
                svgParsed != null -> {
                    AssistantSvgCard(p = p, svg = svgParsed, code = artifact.payloadText, showSaveAction = false)
                }
                table != null -> {
                    AssistantTableView(
                        p,
                        table,
                        AssistantRichBlock(0, 0, artifact.payloadText.length, emptyList(), false, table = table),
                        Int.MAX_VALUE,
                    )
                }
                artifact.category == LibraryCategory.Images -> {
                    HorizontalPager(
                        state = pager,
                        key = { pages[it].id },
                        modifier = Modifier.fillMaxWidth().height(280.dp).testTag("library-image-pages"),
                    ) { index ->
                        LibraryPicture(pages[index], cache, actions, Modifier.fillMaxSize(), full = true)
                    }
                    if (pages.size > 1) Text("${pager.currentPage + 1} / ${pages.size}", Modifier.align(Alignment.CenterHorizontally))
                }
                reference?.mime == "text/markdown" && reference.size <= MAX_REPORT_SOURCE_BYTES && actions.reportExports != null -> {
                    ReportExportPreview(artifact, actions)
                }
                reference?.mime == "text/markdown" && reference.size > MAX_REPORT_SOURCE_BYTES -> {
                    Text("报告超过服务端 8 MiB 导出上限，仍可保存完整原件。")
                }
                large -> Unit
                artifact.kind == LibraryArtifactKind.ATTACHMENT -> {
                    Text(artifact.subtitle)
                }
                artifact.previewOnly && artifact.kind != LibraryArtifactKind.TEXT -> Unit
                artifact.payloadText.isNotBlank() -> {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                                .padding(12.dp),
                    ) {
                        Text(
                            text = artifact.payloadText,
                            color = scheme.onSurface,
                            fontSize = 13.5.sp,
                            lineHeight = 20.sp,
                            maxLines = if (artifact.kind == LibraryArtifactKind.TEXT) Int.MAX_VALUE else 12,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                artifact.subtitle.isNotBlank() -> {
                    Text(
                        text = artifact.subtitle,
                        color = scheme.onSurfaceVariant,
                        fontSize = 13.5.sp,
                        lineHeight = 20.sp,
                    )
                }
            }

            if (streamSave) {
                ManagedSaveCard(artifact, actions, { actions.canRead(artifact) }, showTitle = false)
            } else if (reference != null && actions.downloadable(artifact)) {
                HermesButton(
                    text = "保存到下载",
                    style = HermesButtonStyle.Tonal,
                    leadingIcon = AppIconName.Download,
                    onClick = { save.toDownloads(artifact.title, reference.mime) { actions.download(artifact) } },
                )
            }

            // Contextual secondary actions (strictly sanitized)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
                    svgParsed != null -> {
                        val svgName = sanitizeExportFileName(artifact.title, "svg", "diagram")
                        HermesButton(
                            text = "保存 SVG",
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Download,
                            modifier = Modifier.weight(1f),
                            onClick = { save(svgName, "image/svg+xml") { artifact.payloadText.encodeToByteArray() } },
                        )
                    }
                    csvData != null -> {
                        val csvName = sanitizeExportFileName(artifact.title, "csv", "table")
                        HermesButton(
                            text = "导出 CSV",
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Download,
                            modifier = Modifier.weight(1f),
                            onClick = { save(csvName, "text/csv") { csvData.encodeToByteArray() } },
                        )
                    }
                    !streamSave && actions.downloadable(artifact) -> {
                        val mime = artifact.picture?.mime ?: artifact.deliveryReference()?.mime ?: requireNotNull(artifact.group?.file).mime
                        HermesButton(
                            text =
                                when {
                                    artifact.deliveryReference() != null -> "保存当前文件"
                                    artifact.picture != null -> "保存图片"
                                    else -> "保存原件"
                                },
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Download,
                            modifier = Modifier.weight(1f),
                            onClick = { save(artifact.title, mime) { actions.download(artifact) } },
                        )
                    }
                    safeUrl != null -> {
                        HermesButton(
                            text = "打开链接",
                            style = HermesButtonStyle.Tonal,
                            modifier = Modifier.weight(1f),
                            onClick = { if (actions.canRead(artifact)) onOpenExternalUrl(safeUrl) },
                        )
                    }
                }

                HermesButton(
                    text = if (artifact.previewOnly) "查看原消息" else artifact.originLabel(),
                    style = HermesButtonStyle.Primary,
                    modifier = Modifier.weight(1f),
                    onClick = { onJumpToSession(artifact) },
                )
            }
        }
    }
}
