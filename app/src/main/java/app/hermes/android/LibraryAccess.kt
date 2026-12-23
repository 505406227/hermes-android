package app.hermes.android

internal enum class LibraryCategory(
    val label: String,
) {
    All("全部"),
    Images("图片"),
    Files("文件"),
    Tables("表格与图表"),
    Links("链接"),
    Text("正文"),
    Proposals("日程与提议"),
}

internal val SafeLibraryArtifact.category: LibraryCategory
    get() =
        when (kind) {
            LibraryArtifactKind.DIAGRAM, LibraryArtifactKind.TABLE -> LibraryCategory.Tables
            LibraryArtifactKind.LINK -> LibraryCategory.Links
            LibraryArtifactKind.ATTACHMENT -> {
                val file = group?.file
                if (picture != null ||
                    deliveryReference()?.mime?.startsWith("image/") == true ||
                    file?.kind == "image" &&
                    file.mime.startsWith("image/")
                ) {
                    LibraryCategory.Images
                } else {
                    LibraryCategory.Files
                }
            }
            LibraryArtifactKind.TEXT -> LibraryCategory.Text
            LibraryArtifactKind.CALENDAR_OR_PROPOSAL -> LibraryCategory.Proposals
        }

internal fun SafeLibraryArtifact.sourceRoom(
    rooms: List<HostedGroupRoom>,
    readable: (HostedGroupRoom) -> Boolean,
): HostedGroupRoom? {
    val source = group ?: return null
    if (!source.valid || (kind == LibraryArtifactKind.ATTACHMENT) != (source.file != null)) return null
    val room = rooms.singleOrNull { it.key == sessionId && it.profile == profile && it.created } ?: return null
    return room.takeIf(readable)
}

/** Never let a stale group entry fall through to a private conversation of the same name. */
internal fun SafeLibraryArtifact.accessibleInLibrary(
    canDisplay: (String) -> Boolean,
    denied: (String, String) -> Boolean,
    aliases: (String, String) -> Set<String>,
    room: (SafeLibraryArtifact) -> HostedGroupRoom?,
): Boolean {
    if (!canDisplay(profile) || sessionId.isBlank()) return false
    if (kind == LibraryArtifactKind.ATTACHMENT && payloadText.startsWith("delivery:") && deliveryReference() == null) return false
    if (safeHttpsUrl != null && isSafeLibraryHttpsUrl(safeHttpsUrl) == null) return false
    if (group != null ||
        sessionId.startsWith("group:") ||
        (kind == LibraryArtifactKind.ATTACHMENT && payloadText.startsWith("group:"))
    ) {
        return room(this) != null
    }
    return privateLibrarySourceAllowed(profile, sessionId, denied, aliases)
}

internal fun privateLibrarySourceAllowed(
    profile: String,
    sessionId: String,
    denied: (String, String) -> Boolean,
    aliases: (String, String) -> Set<String>,
): Boolean =
    nativeProfileName.matches(profile) &&
        profile !in setOf("all", "current") &&
        sessionId.isNotBlank() &&
        !sessionId.startsWith("group:") &&
        sessionId.sessionProfile() == null &&
        !denied(profile, sessionId) &&
        aliases(profile, sessionId).none { denied(profile, it) }

internal fun filterLibraryArtifacts(
    artifacts: List<SafeLibraryArtifact>,
    category: LibraryCategory = LibraryCategory.All,
    query: String = "",
    keptOnly: Boolean = false,
): List<SafeLibraryArtifact> {
    val word = query.trim()
    return artifacts
        .asSequence()
        .mapNotNull(::sanitizeLibraryArtifactForDisplay)
        .filter { item ->
            when {
                keptOnly && !item.kept -> false
                category != LibraryCategory.All -> category == item.category
                word.isNotEmpty() || item.kept -> true
                else -> item.kind != LibraryArtifactKind.LINK && item.kind != LibraryArtifactKind.CALENDAR_OR_PROPOSAL
            }
        }.filter { item ->
            word.isEmpty() ||
                item.title.contains(word, true) ||
                item.subtitle.contains(word, true) ||
                item.sessionTitle.contains(word, true) ||
                item.profile.contains(word, true) ||
                item.kind == LibraryArtifactKind.TEXT &&
                item.payloadText.contains(word, true) ||
                item.safeHttpsUrl?.contains(word, true) == true
        }.sortedByDescending { it.timestampMs }
        .toList()
}

internal fun libraryCategories(
    items: List<SafeLibraryArtifact>,
    active: LibraryCategory,
): List<LibraryCategory> =
    LibraryCategory.entries.filter { kind ->
        kind == LibraryCategory.All || kind == active || items.any { it.category == kind }
    }

/** Chat and library labels and timestamps can differ. Match only a stamped receipt
 * for the same physical source. Never downgrade an already bound byte proof. */
internal fun SafeLibraryArtifact.sameDeliveryAs(reply: SafeLibraryArtifact): Boolean {
    val source = reply.deliveryReference() ?: return false
    return indexOwner == reply.indexOwner &&
        deliveryReference()?.pathKey == source.pathKey &&
        profile == reply.profile &&
        sessionId == reply.sessionId &&
        messageId == reply.messageId &&
        payloadText == reply.payloadText &&
        title == reply.title &&
        (reply.writeDigest == null || writeDigest == reply.writeDigest || writeDigest.upgradesWriteDigest(reply.writeDigest))
}
