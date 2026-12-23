package app.hermes.android

/** No transport handles or message text leave memory. IDs of search results are not authority. */
internal class HistorySearchRequest(
    val query: String,
    val search: SessionQueryScope? = null,
)

internal class DirectedProject(
    val owner: TaskOwner,
    val listing: ProjectListing,
)

internal data class PaletteAudience(
    val login: Int,
    val authentication: Long,
    val owners: Map<String, TaskOwner>,
    val origin: TaskLocation?,
    val originHistory: Long,
)

internal data class PaletteHistory(
    val location: TaskLocation,
    val epoch: Long,
    val title: String,
    val messages: List<ChatMsg>,
) {
    fun resolve(access: TaskAccess): SessionState? =
        access.resolve(location)?.takeIf {
            it.historyEpoch == epoch &&
                it.historySessionId == location.historySessionId &&
                it.hostedRoomKey == null &&
                !it.placeholderSid
        }
}

internal sealed interface PaletteProof {
    val permission: DeliveryPermission? get() = null

    data class Session(
        val entry: DirectorySession?,
        val history: PaletteHistory?,
        override val permission: DeliveryPermission? = null,
    ) : PaletteProof

    data class Message(
        val history: PaletteHistory,
        val row: ChatMsg,
    ) : PaletteProof

    data class Group(
        val room: HostedGroupRoom,
    ) : PaletteProof

    data class Project(
        val listing: ProjectListing,
    ) : PaletteProof

    data class Artifact(
        val item: SafeLibraryArtifact,
        override val permission: DeliveryPermission? = null,
    ) : PaletteProof

    data class Tracked(
        val item: TrackedArtifact,
        val openFile: Boolean = false,
        override val permission: DeliveryPermission? = null,
    ) : PaletteProof

    data class Schedule(
        val task: ScheduledTask,
    ) : PaletteProof
}

internal fun DirectorySession.paletteSession(
    profileLabel: String?,
    history: PaletteHistory?,
    permission: DeliveryPermission? = null,
): CommandPaletteSessionEntry? {
    val profile = sessionId.sessionProfile() ?: return null
    val raw = sessionId.rawSessionId()
    if (sessionId != profileSessionKey(profile, raw)) return null
    if (raw.isBlank() || raw.sessionProfile() != null || allKnownKeys().any { it.sessionProfile()?.let { p -> p != profile } == true }) {
        return null
    }
    return CommandPaletteSessionEntry(
        sessionId = raw,
        title = title.ifBlank { raw },
        profileId = profile,
        profileLabel = profileLabel ?: profile,
        updatedAtMs = lastActiveAt * 1000L,
        pinned = pinned,
        archived = archived,
        proof = PaletteProof.Session(this, history, permission),
    )
}

internal fun PaletteHistory.messagesForSearch(): List<CommandPaletteMessageEntry> =
    messages.mapNotNull { message ->
        // Respect the same public-body filtering as local history search. An explicit
        // empty public body represents a hidden block and must not fall back to raw text.
        val text = message.sessionSearchBody()?.text?.trim() ?: return@mapNotNull null
        CommandPaletteMessageEntry(
            // Local rows have no portable ID. This token is only a list key. Navigation uses
            // the captured original and its physical history, never an index or the list key.
            messageId = message.serverId?.toString() ?: taskKey(epoch.toString(), System.identityHashCode(message).toString()),
            sessionId = location.historySessionId ?: location.sessionId ?: location.sessionKey,
            sessionTitle = title.ifBlank { "当前对话" },
            snippet = text,
            role = message.role,
            profileId = location.owner.profile,
            sentAtMs = message.sentAt,
            proof = PaletteProof.Message(this, message),
        )
    }

/** Include the local catalog while disconnected. Absence from a model snapshot says
 * nothing about credentials or reachability for an uncached provider. */
internal fun List<CommandPaletteProviderEntry>.withLocalProviderCatalog(): List<CommandPaletteProviderEntry> {
    fun terms(entry: ProviderCatalogEntry) = entry.aliases + entry.regions.flatMap { listOf(it.id, it.label) }
    val canonical = ProviderCatalog.entries.associateBy { it.id }
    val resolved = map { provider -> provider to (canonical[provider.slug] ?: ProviderCatalog.byId(provider.slug)) }
    val included = resolved.mapNotNullTo(mutableSetOf()) { it.second?.id }
    return resolved.map { (item, catalog) ->
        if (catalog == null) item else item.copy(searchTerms = listOf(catalog.id, catalog.displayName) + terms(catalog))
    } +
        ProviderCatalog.entries.filterNot { it.id in included }.map {
            CommandPaletteProviderEntry(
                slug = it.id,
                name = it.displayName,
                configurationKnown = false,
                searchTerms = terms(it),
            )
        }
}

internal fun List<CustomEndpointEntry>.requestedEndpoint(slug: String): CustomEndpointEntry? {
    if (!slug.startsWith("custom:")) return null
    val id = slug.removePrefix("custom:").takeIf(String::isNotBlank) ?: return null
    return singleOrNull { it.id == slug || it.id == id }
}

internal fun CommandPaletteSearchHit.displayExcerpt(): CommandPaletteSearchHit {
    if (item.category != CommandPaletteCategory.MESSAGE || item.title.length <= 140) return this
    val start = ((titleHighlights.firstOrNull()?.start ?: 0) - 16).coerceAtLeast(0)
    val end = (start + 136).coerceAtMost(item.title.length)
    val from = if (start > 0 && item.title[start].isLowSurrogate()) start - 1 else start
    val to = if (end < item.title.length && item.title[end - 1].isHighSurrogate()) end + 1 else end
    val offset = if (from > 0) 1 else 0
    val text = (if (from == 0) "" else "…") + item.title.substring(from, to) + (if (to < item.title.length) "…" else "")
    return copy(
        item = item.copy(title = text),
        titleHighlights =
            titleHighlights.mapNotNull { span ->
                val a = span.start.coerceAtLeast(from)
                val b = span.endExclusive.coerceAtMost(to)
                if (a >= b) null else CommandPaletteMatchSpan(a - from + offset, b - from + offset)
            },
    )
}
