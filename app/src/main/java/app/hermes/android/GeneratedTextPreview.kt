package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The snapshot reader streams reports independently of the in-memory attachment budget.
internal val DeliveryReference.canPreviewReport: Boolean
    get() = mime == "text/markdown" && size in 1L..MAX_REPORT_SOURCE_BYTES

internal val DeliveryReference.hasLibraryPreview: Boolean
    get() =
        canPreviewReport ||
            !large &&
            (
                mime.startsWith("image/") || mime in setOf("text/plain", "text/csv", "text/tab-separated-values")
            )

/** The editor rechecks a full UTF-8 snapshot against the pinned preview digest.
 * Only Markdown has a streaming preview beyond the composer limit. */
internal val DeliveryReference.canEditPreview: Boolean
    get() = !media && mime.startsWith("text/") && hasLibraryPreview && size in 1L..MAX_WORKSPACE_TEXT_EDIT_BYTES.toLong()

internal data class TextDeliveryPreview(
    val text: String,
    val table: AssistantTable?,
    val partial: Boolean,
)

/** Decode only the confirmed original. Never render HTML, resolve embedded links,
 * or publish sanitized display text in place of the original attachment. */
internal fun textDeliveryPreview(
    bytes: ByteArray,
    mime: String,
): TextDeliveryPreview {
    val decoded = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    if ('\u0000' in decoded) throw ApiException("文件含有二进制内容。请保存原件后查看。")
    // The shared prose sanitizer trims. In a file those tabs can be empty TSV
    // cells, and trailing line breaks belong to the plain-text preview too.
    val head = decoded.take(MAX_LIBRARY_PAYLOAD_CHARS)
    val cleaned = sanitizeLibraryTextPayload(head)
    val display = head.takeWhile(Char::isWhitespace) + cleaned + head.takeLastWhile(Char::isWhitespace)
    val partial = decoded.length > head.length || display.length > MAX_LIBRARY_PAYLOAD_CHARS
    val visible = display.take(MAX_LIBRARY_PAYLOAD_CHARS)
    val text = if (visible.lastOrNull()?.isHighSurrogate() == true) visible.dropLast(1) else visible
    if (text.isBlank() || containsForbiddenHostPath(text) || hasPrivateLibraryUrl(text)) {
        throw ApiException("无法安全预览。请保存原件后查看。")
    }
    val table =
        if (partial) {
            null
        } else {
            when (mime) {
                "text/csv" -> delimitedLibraryTable(text, ',')
                "text/tab-separated-values" -> delimitedLibraryTable(text, '\t')
                else -> null
            }
        }
    return TextDeliveryPreview(text, table, partial)
}

@Composable
internal fun LibraryBodyText(text: String) {
    val sections =
        remember(text) {
            buildList {
                var start = 0
                while (start < text.length) {
                    var end = minOf(start + 1024, text.length)
                    if (end < text.length) {
                        val line = text.lastIndexOf('\n', end - 1)
                        if (line > start + 512) end = line + 1
                        if (text[end - 1].isHighSurrogate() || text[end - 1] == '\r' && text[end] == '\n') end--
                    }
                    add(text.substring(start, end))
                    start = end
                }
            }
        }
    SelectionContainer {
        Column(
            Modifier
                .fillMaxWidth()
                .hermesTonalSurface(HermesSurfaceLevel.Low, MaterialTheme.shapes.large)
                .padding(12.dp)
                .testTag("library-text-body"),
        ) {
            for (section in sections) Text(section, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun GeneratedTextPreview(
    item: SafeLibraryArtifact,
    actions: LibraryActions,
    onVerified: (Boolean) -> Unit,
) {
    val source = item.deliveryReference() ?: return
    var retry by remember(item) { mutableIntStateOf(0) }
    var result by remember(item, retry) { mutableStateOf<TextDeliveryPreview?>(null) }
    var problem by remember(item, retry) { mutableStateOf<String?>(null) }
    val authorized = remember(item, actions.accessId, retry) { actions.captureItem(item) }

    LaunchedEffect(item, actions.accessId, retry) {
        onVerified(false)
        val transfer = actions.captureItem(item, transfer = true)
        try {
            if (!transfer() || !actions.downloadable(item)) throw ApiException(FILE_SOURCE_CHANGED)
            val bytes = actions.download(item)
            if (bytes.size.toLong() != source.size || !transfer()) throw ApiException(WORKSPACE_CHANGED)
            val read = withContext(Dispatchers.Default) { textDeliveryPreview(bytes, source.mime) }
            if (!transfer()) throw ApiException(FILE_SOURCE_CHANGED)
            result = read
            onVerified(true)
        } catch (stop: CancellationException) {
            throw stop
        } catch (error: ApiException) {
            problem = error.message ?: "暂时无法读取原件，请重试。"
        } catch (_: Exception) {
            problem = "无法读取正文。请保存原件后查看。"
        }
    }
    val current = result
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            !authorized() -> Text(FILE_SOURCE_CHANGED)
            problem != null -> {
                Text(problem.orEmpty(), color = MaterialTheme.colorScheme.error)
                WorkspaceFileButton("重新读取", icon = AppIconName.Refresh) { retry++ }
            }
            current == null ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .hermesTonalSurface(HermesSurfaceLevel.Low, MaterialTheme.shapes.large)
                        .padding(12.dp)
                        .semantics { contentDescription = "正在读取原件" },
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    listOf(0.56f, 0.92f, 0.84f, 0.68f).forEach { fraction ->
                        HermesShimmerBox(
                            modifier = Modifier.fillMaxWidth(fraction).height(12.dp),
                            shape = RoundedCornerShape(6.dp),
                        )
                    }
                }
            current.table != null ->
                AssistantTableView(
                    LocalPalette.current,
                    current.table,
                    AssistantRichBlock(0, 0, current.text.length, emptyList(), false, table = current.table),
                    Int.MAX_VALUE,
                )
            else -> {
                if (current.partial) FileHint("只显示开头。请保存原件查看全文。")
                LibraryBodyText(current.text)
            }
        }
    }
}
