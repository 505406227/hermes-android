package app.hermes.android

/** Parent rows are display-only until the child supplies its own history and row identifiers. */
internal fun forkPreview(
    parent: List<ChatMsg>,
    sourceRowIds: List<Long>?,
): List<SubagentTimelineMessage> {
    if (sourceRowIds.isNullOrEmpty()) return emptyList()
    val loaded = parent.associateBy { it.serverId }
    return sourceRowIds.mapNotNull { id ->
        val row = loaded[id] ?: return@mapNotNull null
        if (row.role != "user" && row.role != "assistant") return@mapNotNull null
        val text = row.parts.filterIsInstance<Part.Text>().filter { it.text.isNotBlank() }
        if (text.isEmpty() && row.attachmentNames.isEmpty()) return@mapNotNull null
        SubagentTimelineMessage(
            row.copy(
                parts = text,
                serverId = null,
                nativeAdmissionId = null,
                completedReply = row.replyBodyForActions() != null,
            ),
        )
    }
}
