package app.hermes.android

/** Routing is narrow. A denied identity still blocks access unless it belongs to a different confirmed branch. */
internal fun DirectorySession.branchAccessKeys(
    routed: DirectorySession,
    forkChildKeys: Set<String>,
    forkParentsByChild: Map<String, Set<String>> = emptyMap(),
    allowLegacyParentFallback: Boolean = false,
): Set<String> {
    val ids = routed.routingKeys(forkChildKeys, forkParentsByChild)
    val profile = routed.storedSessionId.sessionProfile()
    val ancestors =
        if (routed.isRealFork(forkChildKeys)) {
            val verified = declaredForkParents(forkParentsByChild)
            val legacyParent =
                if (allowLegacyParentFallback &&
                    verified.isEmpty() &&
                    forkParentsByChild.isEmpty() &&
                    branchedFrom.isNullOrBlank() &&
                    forkAfterRowId == null &&
                    storedSessionId in forkChildKeys &&
                    sessionId.isNotBlank() &&
                    sessionId != storedSessionId &&
                    lineageRootId == sessionId
                ) {
                    setOf(sessionId)
                } else {
                    emptySet()
                }
            verified + legacyParent
        } else {
            emptySet()
        }
    return ids +
        allKnownKeys().filterNot { key ->
            key.sessionProfile() == profile && (key in forkChildKeys || key in ancestors)
        }
}

internal fun DirectorySession.sidebarIds(forkChildKeys: Set<String> = emptySet()): Set<String> =
    if (isRealFork(forkChildKeys)) {
        setOf(sessionId, storedSessionId).filterTo(linkedSetOf()) { it.isNotBlank() }
    } else {
        aliases + setOf(sessionId, storedSessionId, lineageRootId)
    }

/** A fork edge comes from a confirmed branch. Directory aliases only resolve its endpoints. */
internal fun sidebarForkTree(
    recent: List<SessionSidebarItem>,
    links: List<SessionForkLink>,
    create: (id: String, title: String) -> SessionSidebarItem,
): List<SessionSidebarItem> {
    if (links.isEmpty()) return recent
    val rows = recent.associateByTo(linkedMapOf()) { it.key }
    val identities = mutableMapOf<String, String>()
    recent.forEach { row -> row.sessionIds.forEach { id -> identities.putIfAbsent(id, row.key) } }

    fun resolve(
        id: String,
        alias: String?,
        title: String,
    ): String? {
        val existing = identities[id] ?: alias?.let(identities::get)
        if (existing != null) {
            identities.putIfAbsent(id, existing)
            if (!alias.isNullOrBlank()) identities.putIfAbsent(alias, existing)
            return existing
        }
        if (title.isBlank()) return null
        val item = create(id, title)
        rows.putIfAbsent(item.key, item)
        item.sessionIds.forEach { identities.putIfAbsent(it, item.key) }
        if (!alias.isNullOrBlank()) identities.putIfAbsent(alias, item.key)
        return item.key
    }

    val parents = mutableMapOf<String, String>()
    val children = mutableMapOf<String, MutableList<String>>()
    val forks = mutableSetOf<String>()

    fun root(key: String): String {
        var ancestor = key
        while (true) ancestor = parents[ancestor] ?: return ancestor
    }
    for (edge in links) {
        val childId = edge.childSessionId
        val parentId = edge.parentSessionId
        if (childId.isBlank() || parentId.isBlank() || childId == parentId || childId == edge.parentAlias) continue
        val child = resolve(childId, null, edge.childTitle.ifBlank { "分支会话" }) ?: continue
        if (child in parents) continue
        val parent = resolve(parentId, edge.parentAlias, edge.parentTitle)
        if (parent == null) {
            forks.add(child)
            continue
        }
        // Since a child gets at most one parent, finding its root here also detects a cycle.
        if (root(parent) == child) continue
        parents[child] = parent
        children.getOrPut(parent) { mutableListOf() }.add(child)
        forks.add(child)
    }

    // The newest visible member places its family. Within it, preserve the store's A/B lane order.
    val roots = rows.keys.mapTo(linkedSetOf(), ::root)
    return buildList {
        val stack = ArrayDeque<Pair<String, Int>>()
        for (key in roots) {
            stack.addLast(key to 0)
            while (stack.isNotEmpty()) {
                val (current, depth) = stack.removeLast()
                val row = rows.getValue(current)
                add(row.copy(forkDepth = depth, isFork = row.isFork || current in forks))
                children[current]?.asReversed()?.forEach { stack.addLast(it to depth + 1) }
            }
        }
    }
}
