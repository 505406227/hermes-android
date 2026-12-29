package app.hermes.android

internal fun SessionState.applyMergedDirectorySource(dirEntry: DirectorySession) {
    val resolvedSource = resolveSessionSourceChannel(dirEntry.source, sourceChannel)
    when {
        isExternalChannelSource(resolvedSource) -> sourceChannel = resolvedSource
        dirEntry.isUnknownSource -> sourceChannel = null
        !resolvedSource.isNullOrBlank() -> sourceChannel = resolvedSource
    }
}

internal fun SessionState.hasLiveCheckpoint(): Boolean =
    live != null || nativePending != null || observedNative != null || firstPhoneInput != null

private fun SessionState.hasNonBlankAdmission(): Boolean =
    !nativePending?.admissionId.isNullOrBlank() || !observedNative?.admissionId.isNullOrBlank()

internal fun SessionState.liveReceiptIdentity(): LiveReceiptIdentity =
    LiveReceiptIdentity(
        nativeAdmission = nativePending?.admissionId?.trim()?.takeIf(String::isNotBlank),
        observedAdmission = observedNative?.admissionId?.trim()?.takeIf(String::isNotBlank),
        submissionKey =
            lastCreateKey.trim().takeIf(String::isNotBlank)
                ?: live?.createKey?.trim()?.takeIf(String::isNotBlank)
                ?: firstPhoneInput?.attempt?.trim()?.takeIf(String::isNotBlank),
        hasLocalSubmission = nativePending != null || firstPhoneInput != null || (live != null && observedNative == null),
        hasObserved = observedNative != null,
        fallback = listOf(nativePending, observedNative, firstPhoneInput, pendingText),
    )

internal fun mergeColdStartCollisionPolicy(
    s: SessionState,
    item: SavedSession,
    accountKey: String? = null,
    prevQuarantined: Boolean = s.forkQuarantined,
): Boolean {
    val prevPolicy = s.writePolicy
    val prevAttachment = s.attachmentState
    val prevPlaceholder = s.placeholderSid
    val prevSource = s.sourceChannel
    val prevBotProfile = s.botProfile
    val prevArchivedKnown = s.archivedKnown
    val prevDesktopUnconfirmed = s.desktopUnconfirmed
    val prevDirectoryLegacy = s.directoryLegacy
    val prevCheckpoint = s.hasLiveCheckpoint()
    val prevReceipt = Triple(s.nativePending, s.observedNative, s.firstPhoneInput)
    if (item.legacyUnattachable) s.attachmentState = AttachmentState.Unattachable
    if (item.desktopUnconfirmed) {
        if (s.queue.entries.isNotEmpty() && !s.queue.paused) s.saveComposer(s.queue.copy(paused = true))
        s.desktopUnconfirmed = true
    }
    if (item.directoryLegacy) s.directoryLegacy = true
    val sHadArchiveOnly = s.placeholderSid || s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
    val itemHasCheckpoint = item.hasLiveCheckpoint()
    val sHasCheckpoint = s.hasLiveCheckpoint()
    val archiveCheckpointConflict =
        (sHadArchiveOnly && itemHasCheckpoint) || (item.localArchive && (sHasCheckpoint || itemHasCheckpoint))
    if (archiveCheckpointConflict) {
        s.placeholderSid = false
        if (s.historyError == "此旧任务已保存在本机，无法核对发送结果") s.historyError = null
    } else if (item.localArchive) {
        s.placeholderSid = true
    }
    val sameSessionOrMissing =
        s.sessionId == item.sid &&
            (s.botProfile == item.botProfile || s.botProfile == null || item.botProfile == null)
    val shouldAdoptItemCheckpoint =
        itemHasCheckpoint &&
            (
                (!sHasCheckpoint && (archiveCheckpointConflict || (!item.localArchive && sameSessionOrMissing))) ||
                    (
                        s.live == null &&
                            sHasCheckpoint &&
                            !s.hasNonBlankAdmission() &&
                            item.hasNonBlankAdmission() &&
                            s.liveReceiptIdentity().sameReceiptAs(item.liveReceiptIdentity())
                    )
            )
    if (shouldAdoptItemCheckpoint) {
        s.lastCreateKey = item.createKey.orEmpty()
        s.pendingText = item.pendingText.orEmpty()
        s.nativePending = item.nativePending
        s.observedNative = item.observedNative
        s.firstPhoneInput =
            item.firstPhoneInput?.takeIf {
                accountKey == null ||
                    (it.belongsTo(accountKey, item.botProfile, item.sid) && item.nativePending?.admissionId.isNullOrBlank())
            }
    }
    val itemUnknownSource =
        !isVerifiedDirectSource(item.sourceChannel) && !isExternalChannelSource(item.sourceChannel)
    val deterministicExternal = pickDeterministicExternalSource(s.sourceChannel, item.sourceChannel)
    if (deterministicExternal != null) {
        s.sourceChannel = deterministicExternal
    } else if (
        (item.sourceUnverified || itemUnknownSource || archiveCheckpointConflict) &&
        !s.sourceChannel.isNullOrBlank()
    ) {
        s.sourceChannel = null
    }
    if (item.forkQuarantined || s.forkQuarantined) {
        s.forkQuarantined = true
    }
    if (item.archived || s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)) {
        s.archivedKnown = true
    }
    s.writePolicy =
        when {
            !archiveCheckpointConflict &&
                (
                    s.placeholderSid ||
                        item.localArchive ||
                        s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
                ) ->
                SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
            (
                (s.botProfile.isNullOrBlank() || item.botProfile.isNullOrBlank()) &&
                    (s.sessionId != null || item.sid.isNotBlank())
            ) ||
                s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing) ->
                SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing)
            s.attachmentState == AttachmentState.Unattachable ||
                item.legacyUnattachable ||
                s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable) ->
                SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
            s.forkQuarantined -> SessionWritePolicy.PendingSourceVerification
            s.archivedKnown || s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) ->
                SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
            isExternalChannelSource(s.sourceChannel) ->
                SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, externalChannelDisplayLabel(s.sourceChannel))
            archiveCheckpointConflict ||
                item.localArchive ||
                item.sourceUnverified ||
                !isVerifiedDirectSource(item.sourceChannel) ->
                SessionWritePolicy.PendingSourceVerification
            else -> s.writePolicy
        }
    if (s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing)) {
        s.botProfile = null
    }
    if (s.forkQuarantined ||
        s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing) ||
        s.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
    ) {
        s.readingPosition = null
        s.subagentWatchJob?.cancel()
        s.subagentWatchJob = null
    }
    return (!prevQuarantined && s.forkQuarantined) ||
        s.writePolicy != prevPolicy ||
        s.attachmentState != prevAttachment ||
        s.placeholderSid != prevPlaceholder ||
        s.sourceChannel != prevSource ||
        s.botProfile != prevBotProfile ||
        s.archivedKnown != prevArchivedKnown ||
        s.desktopUnconfirmed != prevDesktopUnconfirmed ||
        s.directoryLegacy != prevDirectoryLegacy ||
        s.hasLiveCheckpoint() != prevCheckpoint ||
        Triple(s.nativePending, s.observedNative, s.firstPhoneInput) != prevReceipt
}
