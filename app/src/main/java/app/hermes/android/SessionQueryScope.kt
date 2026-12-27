package app.hermes.android

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf

/** Deliver an acknowledged title only to search results open under the same account and Bot grants. */
internal class SearchTitleUpdates {
    private val visible = mutableSetOf<SearchResultTitles>()

    fun observe(results: SearchResultTitles): () -> Unit {
        visible += results
        return { visible.remove(results) }
    }

    fun confirmed(
        profile: String,
        physicalId: String,
        title: String,
    ) {
        if (title.isBlank()) return
        val key = profileSessionKey(profile, physicalId)
        visible.forEach { it.confirmed[key] = title }
    }
}

/** Discard these corrections on a new search. Never resubmit a query to refresh a title. */
internal class SearchResultTitles {
    val confirmed = mutableStateMapOf<String, String>()

    fun current(hit: RemoteSessionSearchHit): RemoteSessionSearchHit =
        confirmed[profileSessionKey(hit.profile, hit.sessionId)]?.let { hit.copy(title = it) } ?: hit

    fun current(hit: LocalSessionSearchHit): LocalSessionSearchHit =
        confirmed[hit.entry.storedSessionId]?.let { hit.copy(entry = hit.entry.copy(title = it)) } ?: hit
}

internal interface SessionLookup {
    val searchIndex: SessionIdentityIndex? get() = null
    val titleUpdates: SearchTitleUpdates? get() = null
    val participants: Set<String>
    val remoteAvailable get() = participants.isNotEmpty()

    fun canRead(hit: LocalSessionSearchHit): Boolean

    fun canRead(hit: RemoteSessionSearchHit): Boolean

    suspend fun search(
        query: String,
        profile: String?,
        external: Boolean,
        manual: Boolean,
    ): Result<RemoteSessionResults>
}

/** One captured directory and login. A later grant with the same Bot name never inherits these results. */
internal class SessionQueryScope(
    private val tasks: TaskAccess,
    private val sprint: SprintWorkspaceController,
    owners: List<TaskOwner>,
    verified: List<String>,
    private val unauthorized: (Int) -> Unit,
    currentIndex: () -> SessionIdentityIndex,
) : SessionLookup {
    override val searchIndex by derivedStateOf(currentIndex)
    override val titleUpdates = SearchTitleUpdates()
    private val readers = owners.associateBy { it.profile }
    private val targets = verified.mapNotNull(readers::get)
    override val participants = targets.map { it.profile }.toSet()

    override fun canRead(hit: LocalSessionSearchHit): Boolean {
        val entry = hit.entry
        val owner = readers[entry.sessionId.sessionProfile() ?: return false] ?: return false
        return hit.canReadPhysicalHit(searchIndex) { id -> tasks.retains(owner, id) }
    }

    override fun canRead(hit: RemoteSessionSearchHit) = hit.owner != null && hit.owner in targets && hit.current(tasks)

    override suspend fun search(
        query: String,
        profile: String?,
        external: Boolean,
        manual: Boolean,
    ): Result<RemoteSessionResults> =
        sprint.searchRemoteSessions(
            query,
            profile,
            targets,
            external,
            tasks,
            unauthorized,
            manual,
        )
}

internal fun String.fitsRemoteSessionSearch(): Boolean = trim().let { it.isNotEmpty() && it.codePointCount(0, it.length) <= 200 }
