package app.hermes.android

import org.commonmark.node.FencedCodeBlock
import org.json.JSONObject

internal data class WorkgroupReply(
    val proposal: WorkgroupProposal,
    val readableText: String,
)

// Only the final, closed, top-level fence is an invitation to preview. Markdown examples stay readable.
internal fun parseWorkgroupReply(source: String): WorkgroupReply? {
    if (source.length > 220_000 || "mo-workroom" !in source) return null
    val document = assistantMarkdownParser.parse(source)
    val fence = document.lastChild as? FencedCodeBlock ?: return null
    if (fence.info != "mo-workroom" || fence.closingFenceLength == null) return null
    var previous = fence.previous
    while (previous != null) {
        if (previous is FencedCodeBlock && previous.info == "mo-workroom") return null
        previous = previous.previous
    }
    val start = fence.sourceSpans.firstOrNull() ?: return null
    val data =
        try {
            StrictJsonReader(fence.literal, maxDepth = 3, maxKeys = 5, maxItems = MAX_WORKGROUP_MEMBERS, allowScalars = false)
                .read() as? JSONObject ?: return null
        } catch (_: IllegalArgumentException) {
            return null
        }
    val proposal = parseWorkgroupProposal(data) ?: return null
    return WorkgroupReply(proposal, source.substring(0, start.inputIndex - start.columnIndex).trimEnd())
}
