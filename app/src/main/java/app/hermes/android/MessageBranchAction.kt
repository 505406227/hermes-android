package app.hermes.android

internal fun isForkBoundary(
    next: ChatMsg?,
    liveAfter: Boolean,
): Boolean = next?.role == "user" || (next == null && !liveAfter)

internal fun LiveTurn.historyParts(): List<Part> =
    parts.filterNot {
        (native == null && (it is Part.Interim || it is Part.Reasoning || it is Part.Subagent)) ||
            it.pendingQuestionOrApproval() ||
            (it is Part.Text && it.text.isBlank())
    }

internal fun LiveTurn.willShowReplyActions(): Boolean = finished && endedStatus == "completed" && finalTextIndex(historyParts()) != null

private fun ChatMsg.finalReplyPartIndex(): Int? = if (role == "assistant" && completedReply) finalTextIndex(parts) else null

private fun finalTextIndex(parts: List<Part>): Int? {
    if (parts.any { it is Part.Error || (it is Part.Reasoning && !it.done) }) return null
    val index =
        parts.indexOfLast {
            when (it) {
                is Part.Text -> it.text.isNotBlank()
                is Part.Tool, is Part.Subagent, is Part.Interim, is Part.Reasoning -> true
                is Part.Approval -> it.resolved == null
                is Part.Clarify -> it.resolved == null
                else -> false
            }
        }
    return index.takeIf { parts.getOrNull(it) is Part.Text }
}

internal fun ChatMsg.replyBodyForActions(): String? = finalReplyPartIndex()?.let { plainText }

internal data class WorkgroupMessageAction(
    val proposal: WorkgroupProposal,
    val displayed: ChatMsg,
) {
    // A proposal can be the entire reply. Copy and read-aloud still need meaningful text.
    val readableBody: String get() = displayed.plainText.ifBlank { "${proposal.project}\n${proposal.brief}" }
}

internal fun ChatMsg.workgroupMessageAction(): WorkgroupMessageAction? {
    val index = finalReplyPartIndex() ?: return null
    val final = parts[index] as Part.Text
    val reply = parseWorkgroupReply(final.text) ?: return null
    // Interrupted text segments can split the outer Markdown example or repeat the proposal.
    val previousFence =
        parts
            .asSequence()
            .take(index)
            .filterIsInstance<Part.Text>()
            .any { "```" in it.text || "~~~" in it.text }
    if (previousFence && parseWorkgroupReply(plainText)?.proposal != reply.proposal) return null
    val displayed = copy(parts = parts.toMutableList().also { it[index] = Part.Text(reply.readableText) })
    return WorkgroupMessageAction(reply.proposal, displayed)
}
