package app.hermes.android

/** These receipts live with the visible conversation. Rows restored without evidence remain readable plain text. */
internal class SentReferences(
    val question: String,
    val evidence: ReferenceReads,
) {
    fun matches(message: ChatMsg): Boolean =
        message.role == "user" &&
            evidence.selection.valid &&
            message.plainText == evidence.selection.message(question, evidence.legacyInputFormat)
}

internal fun SessionState.referencesFor(message: ChatMsg): SentReferences? {
    if (message.role != "user") return null
    val stream = live?.native
    val evidence = stream?.referenceReads
    val active =
        if (stream?.ownsInput(message) == true && evidence != null) {
            stream.completion
                ?.userRowId
                ?.let { sentReferences[it] }
                ?.takeIf { it.evidence === evidence }
                ?: SentReferences(pendingText, evidence)
        } else {
            message.serverId?.let { sentReferences[it] }
        }
    return active?.takeIf {
        it.evidence.selection.target.profile == botProfile &&
            it.evidence.selection.target.session == historySessionId &&
            it.matches(message)
    }
}

internal fun SessionState.referenceDestination(directory: SessionDirectory): ReferenceTarget? {
    val profile = botProfile ?: return null
    val id = historySessionId ?: return null
    if (hostedRoomKey != null || placeholderSid || previewUnavailable || directoryViewOnly || directoryLegacy) return null
    val row = directory.sessions().singleOrNull { it.storedSessionId == profileSessionKey(profile, id) } ?: return null
    val pinned = referenceTarget?.takeIf { it.profile == profile && it.session == id }
    val draft = queue.draftReferences?.target?.takeIf { it.profile == profile && it.session == id }
    val project = row.projectId ?: pinned?.project ?: draft?.project ?: return null
    return ReferenceTarget(profile, project, id).takeIf { it.valid && row.canReference(it) }
}
