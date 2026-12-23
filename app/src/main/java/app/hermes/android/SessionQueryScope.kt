package app.hermes.android

internal interface SessionLookup {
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
) : SessionLookup {
    private val readers = owners.associateBy { it.profile }
    private val targets = verified.mapNotNull(readers::get)
    override val participants = targets.map { it.profile }.toSet()

    override fun canRead(hit: LocalSessionSearchHit): Boolean {
        val entry = hit.entry
        val owner = readers[entry.sessionId.sessionProfile() ?: return false] ?: return false
        return entry.allKnownKeys().all { key ->
            (key.sessionProfile() == null || key.sessionProfile() == owner.profile) &&
                tasks.retains(owner, key.rawSessionId())
        }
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
