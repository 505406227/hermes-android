package app.hermes.android

internal const val MAX_GIT_TURN_BASELINE_ENTRIES = 32

/**
 * Matches [TaskAccessGitReviewAccess.ownerKey] verbatim so baselines captured on turn dispatch
 * and lookups performed by `GitReviewController` share one collision-free owner identity.
 */
internal fun gitTurnOwnerKey(owner: TaskOwner): String =
    taskKey(
        owner.server,
        owner.account,
        owner.login.toString(),
        owner.authentication.toString(),
        owner.profile,
        owner.grant.toString(),
    )

private fun normalizeBaselineRepoPath(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) return null
    val normalized = normalizeGitRepoPath(trimmed)
    if (normalized.isEmpty() || normalized == "/") return null
    if (normalized.length == 2 && normalized[0].isLetter() && normalized[1] == ':') return null
    if (normalized.split('/').any { it == ".." }) return null
    val isUnixAbs = normalized.startsWith('/') && normalized.length > 1
    val isWindowsAbs =
        normalized.length >= 4 &&
            normalized[0].isLetter() &&
            normalized[1] == ':' &&
            normalized[2] == '/'
    return normalized.takeIf { isUnixAbs || isWindowsAbs }
}

/**
 * Converts tracked artifact file paths into normalized repo-relative paths matching
 * [GitReviewFile.path], strictly rejecting sibling prefixes (e.g. `/repo2/a.kt` for `/repo`),
 * parent traversal (`..`), and artifacts older than `capturedAtMs - 1_000L`.
 */
internal fun resolveAgentTouchedRepoRelativePaths(
    repoPath: String,
    artifactPaths: List<Pair<String, Long>>,
    capturedAtMs: Long,
): Set<String> {
    val root = normalizeBaselineRepoPath(repoPath) ?: return emptySet()
    val windowsPath = root.length >= 4 && root[0].isLetter() && root[1] == ':' && root[2] == '/'
    val prefix = "$root/"
    val minTimestamp = if (capturedAtMs < Long.MIN_VALUE + 1_000L) Long.MIN_VALUE else capturedAtMs - 1_000L
    val touched = LinkedHashSet<String>()
    for ((rawPath, updatedAtMs) in artifactPaths) {
        if (updatedAtMs < minTimestamp) continue
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) continue
        val unified = trimmed.replace('\\', '/')
        if (!unified.startsWith(prefix, ignoreCase = windowsPath)) continue
        val suffix = unified.substring(prefix.length)
        if (suffix.isEmpty() || suffix.endsWith('/')) continue
        val relative = normalizeGitFilePath(suffix)
        if (relative.isEmpty() || relative.startsWith('/') || relative.endsWith('/')) continue
        val segments = relative.split('/')
        if (segments.any { it.isEmpty() || it == ".." || it == "." }) continue
        touched.add(relative)
    }
    return touched
}

/**
 * Thread-safe bounded LRU store holding pre-turn [GitTurnSnapshot] baselines keyed strictly by
 * `(ownerKey, sessionKey, normalizedRepoPath)` with optional same-owner/same-repo `sessionId`
 * alias lookup.
 */
internal class GitTurnBaselineStore(
    private val maxEntries: Int = MAX_GIT_TURN_BASELINE_ENTRIES,
) {
    private data class BaselineKey(
        val ownerKey: String,
        val sessionKey: String,
        val repoPath: String,
    )

    private data class StoredBaseline(
        val snapshot: GitTurnSnapshot,
        val ownerProfile: String?,
        val sessionIds: Set<String>,
        val orderingTimestamp: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<BaselineKey, StoredBaseline>(16, 0.75f, true)

    fun record(
        ownerKey: String,
        sessionKey: String,
        sessionId: String?,
        snapshot: GitTurnSnapshot,
        profile: String? = null,
    ) {
        if (maxEntries <= 0 || ownerKey.isBlank() || sessionKey.isBlank()) return
        if (snapshot.ownerKey.isNotBlank() && snapshot.ownerKey != ownerKey) return
        val normRepo = normalizeBaselineRepoPath(snapshot.repoPath) ?: return
        val cleanSid = sessionId?.trim()?.takeIf(String::isNotEmpty)
        val cleanProfile = profile?.trim()?.takeIf(String::isNotEmpty)
        val incomingOrderTs = snapshot.turnStartedAt ?: snapshot.capturedAtMs
        val key = BaselineKey(ownerKey = ownerKey, sessionKey = sessionKey, repoPath = normRepo)
        val normalizedSnapshot =
            snapshot.copy(
                repoPath = normRepo,
                ownerKey = ownerKey,
                sessionKey = sessionKey,
            )
        synchronized(lock) {
            val existing = entries[key]
            if (existing != null) {
                if (incomingOrderTs < existing.orderingTimestamp) return
                if (incomingOrderTs == existing.orderingTimestamp &&
                    snapshot.capturedAtMs < existing.snapshot.capturedAtMs
                ) {
                    return
                }
            }
            val mergedSids =
                buildSet {
                    existing?.sessionIds?.let(::addAll)
                    if (cleanSid != null) add(cleanSid)
                }
            entries[key] =
                StoredBaseline(
                    snapshot = normalizedSnapshot,
                    ownerProfile = cleanProfile ?: existing?.ownerProfile,
                    sessionIds = mergedSids,
                    orderingTimestamp = incomingOrderTs,
                )
            while (entries.size > maxEntries) {
                val oldest = entries.entries.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
    }

    fun bindSessionId(
        ownerKey: String,
        sessionKey: String,
        sessionId: String,
    ) {
        val cleanSid = sessionId.trim()
        if (ownerKey.isBlank() || sessionKey.isBlank() || cleanSid.isEmpty()) return
        synchronized(lock) {
            val updates = mutableListOf<Pair<BaselineKey, StoredBaseline>>()
            for ((key, value) in entries) {
                if (key.ownerKey == ownerKey && key.sessionKey == sessionKey && cleanSid !in value.sessionIds) {
                    updates += key to value.copy(sessionIds = value.sessionIds + cleanSid)
                }
            }
            for ((key, updated) in updates) {
                entries[key] = updated
            }
        }
    }

    fun latestFor(
        ownerKey: String,
        sessionKey: String,
        sessionId: String?,
        repoPath: String,
    ): GitTurnSnapshot? {
        if (ownerKey.isBlank()) return null
        val normRepo = normalizeBaselineRepoPath(repoPath) ?: return null
        val cleanSid = sessionId?.trim()?.takeIf(String::isNotEmpty)
        synchronized(lock) {
            if (sessionKey.isNotBlank()) {
                val exactKey = BaselineKey(ownerKey = ownerKey, sessionKey = sessionKey, repoPath = normRepo)
                entries[exactKey]?.let { return it.snapshot }
            }
            if (cleanSid == null) return null
            var bestKey: BaselineKey? = null
            var bestEntry: StoredBaseline? = null
            for ((key, value) in entries) {
                if (key.ownerKey != ownerKey || key.repoPath != normRepo || cleanSid !in value.sessionIds) continue
                val currentBest = bestEntry
                if (currentBest == null ||
                    value.orderingTimestamp > currentBest.orderingTimestamp ||
                    (
                        value.orderingTimestamp == currentBest.orderingTimestamp &&
                            value.snapshot.capturedAtMs > currentBest.snapshot.capturedAtMs
                    )
                ) {
                    bestKey = key
                    bestEntry = value
                }
            }
            return bestKey?.let { entries[it]?.snapshot }
        }
    }

    fun clearForSessionKeys(sessionKeys: Set<String>) {
        if (sessionKeys.isEmpty()) return
        synchronized(lock) {
            entries.entries.removeAll { it.key.sessionKey in sessionKeys }
        }
    }

    fun clearForSessionIds(
        sessionIds: Set<String>,
        profile: String? = null,
    ) {
        val cleanIds = sessionIds.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
        if (cleanIds.isEmpty()) return
        val cleanProfile = profile?.trim()?.takeIf(String::isNotEmpty)
        synchronized(lock) {
            entries.entries.removeAll { (_, value) ->
                val profileMatches = cleanProfile == null || value.ownerProfile == cleanProfile
                profileMatches && value.sessionIds.any { it in cleanIds }
            }
        }
    }

    fun clearForOwner(ownerKey: String) {
        if (ownerKey.isBlank()) return
        synchronized(lock) {
            entries.entries.removeAll { it.key.ownerKey == ownerKey }
        }
    }

    fun clearForProfile(profile: String) {
        val cleanProfile = profile.trim()
        if (cleanProfile.isEmpty()) return
        synchronized(lock) {
            entries.entries.removeAll { it.value.ownerProfile == cleanProfile }
        }
    }

    fun retainProfiles(allowed: Set<String>) {
        synchronized(lock) {
            if (allowed.isEmpty()) {
                entries.clear()
            } else {
                entries.entries.removeAll { (_, value) ->
                    value.ownerProfile == null || value.ownerProfile !in allowed
                }
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            entries.clear()
        }
    }
}
