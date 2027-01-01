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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hermes.android.designsystem.HermesWallpaperArea
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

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
    // The opaque delivery:media: marker is never interpreted as a MEDIA: directive.
    // Validate the entire receipt (including its identity) before making this distinction.
    if (artifact.kind == LibraryArtifactKind.ATTACHMENT && artifact.payloadText.startsWith("delivery:")) {
        if (artifact.deliveryReference() == null) return null
    } else if (containsForbiddenHostPath(artifact.payloadText)) {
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

internal data class LibraryChoice(
    val item: SafeLibraryArtifact,
    val authorized: DeliveryPermission,
)

@Composable
internal fun libraryNetwork(actions: LibraryActions): NetworkEnvironment? {
    val context = LocalContext.current
    val service = actions.services?.takeUnless { it.instancePath == ServicePath.LOOPBACK } ?: return null
    val state by remember(service, context) { service.watchNetwork(context) }.collectAsStateWithLifecycle(service.network)
    return state
}

@Composable
internal fun LibraryArtifactsScreen(
    artifacts: List<SafeLibraryArtifact>,
    actions: LibraryActions,
    isSplitPane: Boolean = false,
    onBack: () -> Unit = {},
    onOpenExternalUrl: ((String) -> Unit)? = null,
    initialArtifactId: String? = null,
    refreshing: Boolean = false,
    onRefresh: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val p = LocalPalette.current
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val network = libraryNetwork(actions)
    val focus = LocalFocusManager.current
    val accessibility = LocalAccessibilityManager.current
    var selectedKind by rememberSaveable(actions.owner) { mutableStateOf(LibraryCategory.All) }
    var keptOnly by rememberSaveable(actions.owner) { mutableStateOf(false) }
    var searchQuery by remember(actions.accessId) { mutableStateOf("") }
    val safeAll = remember(artifacts) { artifacts.mapNotNull(::sanitizeLibraryArtifactForDisplay) }
    var preview by remember(actions.accessId, initialArtifactId) {
        val entry = initialArtifactId?.let { id -> safeAll.singleOrNull { it.id == id } }
        mutableStateOf(entry?.let { LibraryChoice(it, actions.captureItem(it)) })
    }
    var removed by remember(actions.accessId) { mutableStateOf<LibraryChoice?>(null) }
    val photos = remember(actions.accessId) { LibraryPhotos() }
    LaunchedEffect(safeAll, photos) { photos.retain(safeAll) }
    LaunchedEffect(removed) {
        if (removed != null) {
            val delayMs = accessibility?.calculateRecommendedTimeoutMillis(7_000L, containsText = true, containsControls = true)
            delay(delayMs ?: 7_000L)
            removed = null
        }
    }

    fun remove(item: SafeLibraryArtifact) {
        val grant = actions.capture(item.profile, item.sessionId)
        if (grant == null || !grant() || !actions.dismiss(item)) {
            Toast.makeText(context, FILE_SOURCE_CHANGED, Toast.LENGTH_SHORT).show()
            return
        }
        preview = null
        removed = LibraryChoice(item, grant)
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

    val documents = phoneOfficeLibrary(actions)
    val shownDocuments =
        remember(documents, selectedKind, searchQuery, keptOnly) {
            if (keptOnly || selectedKind !in setOf(LibraryCategory.All, LibraryCategory.Files)) {
                emptyList()
            } else {
                documents.filter { it.name.contains(searchQuery.trim(), ignoreCase = true) }
            }
        }
    val categories =
        remember(safeAll, selectedKind, documents) {
            val original = libraryCategories(safeAll, selectedKind)
            if (documents.isEmpty()) original else (original + LibraryCategory.Files).distinct().sortedBy { it.ordinal }
        }
    val filtered =
        remember(safeAll, selectedKind, searchQuery, keptOnly, shownDocuments) {
            val results = filterLibraryArtifacts(safeAll, selectedKind, searchQuery, keptOnly)
            if (results.isEmpty() &&
                shownDocuments.isEmpty() &&
                searchQuery.isBlank() &&
                selectedKind == LibraryCategory.All &&
                !keptOnly
            ) {
                // If the only results are links, show them instead of teaching the user to change tabs.
                filterLibraryArtifacts(safeAll, LibraryCategory.Links).ifEmpty {
                    filterLibraryArtifacts(safeAll, LibraryCategory.Proposals)
                }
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

    Column(
        modifier =
            rootModifier.then(
                if (isSplitPane) Modifier else Modifier.readingWallpaper(HermesWallpaperArea.Workbench),
            ),
    ) {
        if (!isSplitPane) {
            HermesPageTopBar(title = "成果", onBack = onBack)
        }

        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .heightIn(min = HandTarget)
                    .hermesTonalSurface(HermesSurfaceLevel.Low, MaterialTheme.shapes.extraLarge)
                    .padding(start = 14.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppIcon(AppIconName.Search, size = 20.dp, tint = scheme.onSurfaceVariant)
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (searchQuery.isEmpty()) {
                    Text(
                        text = "搜索成果、Bot 或对话",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurface),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    cursorBrush = SolidColor(scheme.primary),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag("library-search")
                            .semantics { contentDescription = "搜索成果、Bot 或对话" },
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

        removed?.takeIf { it.authorized() }?.let { choice ->
            Row(
                Modifier.fillMaxWidth().background(scheme.surfaceContainerLow).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("已移除。原消息仍在。", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = {
                    if (!choice.authorized() || !actions.undo(choice.item)) {
                        Toast.makeText(context, "来源已变化。请打开原消息。", Toast.LENGTH_SHORT).show()
                    }
                    removed = null
                }) { Text("撤销") }
            }
        }
        val bodyContent: @Composable () -> Unit = {
            if (filtered.isEmpty() && shownDocuments.isEmpty()) {
                val noFilter = searchQuery.isBlank() && selectedKind == LibraryCategory.All && !keptOnly
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                ) {
                    WorkbenchEmpty(if (noFilter) "暂无成果" else "没有匹配的成果", schedule = false)
                    if (noFilter) {
                        FileHint("长按对话里的消息，可保留正文或图片。")
                    } else {
                        WorkspaceFileButton("清除筛选") {
                            focus.clearFocus()
                            searchQuery = ""
                            selectedKind = LibraryCategory.All
                            keptOnly = false
                        }
                    }
                    network?.accessIssue?.let { FileHint(connectionProblem(LocalResources.current, it)) }
                }
            } else {
                key(selectedKind, searchQuery, keptOnly) {
                    LibraryResults(
                        rows = filtered,
                        documents = shownDocuments,
                        grid = selectedKind == LibraryCategory.Images,
                        actions = actions,
                        cache = photos,
                        network = network,
                        onOpen = {
                            focus.clearFocus()
                            val grant = actions.captureItem(it)
                            if (grant()) preview = LibraryChoice(it, grant)
                        },
                        onDismiss = ::remove,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        if (onRefresh != null) {
            RefreshableContent(
                refreshing = refreshing,
                onRefresh = onRefresh,
                modifier = Modifier.fillMaxWidth().weight(1f),
                content = bodyContent,
            )
        } else {
            Box(Modifier.fillMaxWidth().weight(1f)) { bodyContent() }
        }
    }

    val choice = preview
    val selected =
        choice?.item?.let { prior ->
            safeAll.singleOrNull { it.id == prior.id && it.copy(kept = prior.kept) == prior }
        }
    if (selected != null && choice != null && choice.authorized() && actions.canRead(selected)) {
        val images = filtered.filter { it.category == LibraryCategory.Images }
        val gallery =
            if (selected in images) {
                val albums = libraryRows(images, grid = false)
                if (selectedKind == LibraryCategory.Images) albums.flatten() else albums.first { selected in it }
            } else {
                listOf(selected)
            }
        key(choice) {
            LibraryArtifactPreviewSheet(
                p = p,
                pages = gallery,
                initialPage = gallery.indexOf(selected),
                cache = photos,
                actions = actions,
                onJumpToSession = {
                    if (choice.authorized() && actions.canRead(it)) {
                        preview = null
                        actions.jump(it)
                    }
                },
                network = network,
                onRemove = ::remove,
                closeForDraft = { preview = null },
                onOpenExternalUrl = openUrl,
                onDismiss = {
                    preview = null
                    if (initialArtifactId != null) onBack()
                },
            )
        }
    } else if (choice != null) {
        LaunchedEffect(choice) {
            preview = null
            Toast.makeText(context, FILE_SOURCE_CHANGED, Toast.LENGTH_SHORT).show()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryArtifactPreviewSheet(
    p: Palette,
    pages: List<SafeLibraryArtifact>,
    initialPage: Int,
    cache: LibraryPhotos,
    actions: LibraryActions,
    onJumpToSession: (SafeLibraryArtifact) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    network: NetworkEnvironment?,
    onRemove: (SafeLibraryArtifact) -> Unit,
    closeForDraft: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val pager = rememberPagerState(initialPage = initialPage) { pages.size }
    val artifact = pages.getOrNull(pager.currentPage) ?: return
    val commands = rememberLibraryCommands(artifact, actions, onRemove, closeForDraft)
    if (!commands.available) {
        LaunchedEffect(artifact) { onDismiss() }
        return
    }
    val pagesScope = rememberCoroutineScope()
    val reference = artifact.deliveryReference()
    val large = reference?.large == true
    val streamSave = large || reference?.media == true
    val link = commands.link
    val edited = link?.edited == true
    var verified by remember(artifact.copy(kept = false), actions.accessId) { mutableStateOf(false) }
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
    val owner = artifact.saveOwner(actions.owner, delivery = reference != null && !streamSave)
    var saved by remember(owner, actions.accessId) { mutableStateOf<SavedDelivery?>(null) }
    val save =
        rememberDeliverySaver(
            owner = owner,
            allowed = { actions.canRead(artifact) },
            capture = { actions.captureItem(artifact, transfer = true) },
            onSaved = { saved = it },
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
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = scheme.surfaceContainer,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        LibraryPreviewToolbar(
            item = artifact,
            commands = commands,
            onSource = { if (commands.available) onJumpToSession(artifact) },
            onDismiss = onDismiss,
        )
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(artifact.title, color = scheme.onSurface, style = MaterialTheme.typography.titleMedium)
                val botLabel = rememberBotDisplayLabel(artifact.profile)
                val source = listOfNotNull(botLabel, actions.host, artifact.sessionTitle).filter { it.isNotBlank() }
                FileHint(source.distinct().joinToString(" · "))
            }
            if (link != null && (edited || verified)) {
                WorkspaceFileButton(
                    if (edited) "查看已保存的版本" else "编辑原文件",
                    icon = AppIconName.Edit,
                    click = { commands.edit(link) },
                )
            }
            if (artifact.group?.file != null || reference != null) {
                network?.accessIssue?.let { FileHint(connectionProblem(LocalResources.current, it)) }
            }

            saved?.let { OpenSavedDelivery(it) { reason -> Toast.makeText(context, reason, Toast.LENGTH_SHORT).show() } }
            when {
                edited -> FileHint("原文件已更新。打开已保存的版本可继续编辑或引用到原对话草稿。")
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
                        if (abs(index - pager.currentPage) <= 1) {
                            LibraryPicture(pages[index], cache, actions, Modifier.fillMaxSize(), full = true, network = network)
                        }
                    }
                    if (pages.size > 1) {
                        Row(Modifier.align(Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                            HermesIconButton(AppIconName.Back, "上一张", {
                                pagesScope.launch { pager.scrollToPage((pager.currentPage - 1).coerceAtLeast(0)) }
                            }, enabled = pager.currentPage > 0 && !pager.isScrollInProgress)
                            Text("${pager.currentPage + 1} / ${pages.size}")
                            HermesIconButton(AppIconName.ChevronRight, "下一张", {
                                pagesScope.launch { pager.scrollToPage((pager.currentPage + 1).coerceAtMost(pages.lastIndex)) }
                            }, enabled = pager.currentPage < pages.lastIndex && !pager.isScrollInProgress)
                        }
                    }
                }
                reference?.canPreviewReport == true && actions.reportExports != null -> {
                    ReportExportPreview(artifact, actions) { verified = it }
                }
                reference?.mime == "text/markdown" && reference.size > MAX_REPORT_SOURCE_BYTES -> {
                    Text("报告超过服务端 8 MiB 导出上限，仍可保存完整原件。")
                }
                reference?.hasLibraryPreview == true && !large && reference.mime.startsWith("text/") -> {
                    GeneratedTextPreview(artifact, actions) { verified = it }
                }
                large -> Unit
                artifact.kind == LibraryArtifactKind.ATTACHMENT -> {
                    Text(artifact.subtitle)
                }
                artifact.previewOnly && artifact.kind != LibraryArtifactKind.TEXT -> Unit
                artifact.payloadText.isNotBlank() -> {
                    LibraryBodyText(artifact.payloadText)
                }
                artifact.subtitle.isNotBlank() -> {
                    Text(
                        text = artifact.subtitle,
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            if (!edited && streamSave) {
                ManagedSaveCard(artifact, actions, { actions.canRead(artifact) }, showTitle = false)
            }

            FileActions {
                when {
                    svgParsed != null -> {
                        val svgName = sanitizeExportFileName(artifact.title, "svg", "diagram")
                        HermesButton(
                            text = "保存 SVG",
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Download,
                            onClick = { save(svgName, "image/svg+xml") { artifact.payloadText.encodeToByteArray() } },
                        )
                    }
                    csvData != null -> {
                        val csvName = sanitizeExportFileName(artifact.title, "csv", "table")
                        HermesButton(
                            text = "导出 CSV",
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Download,
                            onClick = { save(csvName, "text/csv") { csvData.encodeToByteArray() } },
                        )
                    }
                    !edited && !streamSave && actions.downloadable(artifact) -> {
                        val mime = artifact.picture?.mime ?: artifact.deliveryReference()?.mime ?: requireNotNull(artifact.group?.file).mime
                        if (reference != null) {
                            HermesButton(
                                text = "保存到下载",
                                style = HermesButtonStyle.Primary,
                                leadingIcon = AppIconName.Download,
                                onClick = { save.toDownloads(artifact.title, reference.mime) { actions.download(artifact) } },
                            )
                        }
                        HermesButton(
                            text =
                                when {
                                    artifact.deliveryReference() != null -> "另存"
                                    artifact.picture != null -> "保存图片"
                                    else -> "保存原件"
                                },
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Download,
                            onClick = { save(artifact.title, mime) { actions.download(artifact) } },
                        )
                    }
                    safeUrl != null -> {
                        HermesButton(
                            text = "打开链接",
                            style = HermesButtonStyle.Tonal,
                            onClick = { if (actions.canRead(artifact)) onOpenExternalUrl(safeUrl) },
                        )
                    }
                }
            }
        }
    }
}
