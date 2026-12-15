package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal class ReferenceUnavailable : Exception("无法核实会话引用，请检查来源、权限和可用工具，或移除引用后再发送")

internal data class ReferenceOptions(
    val keys: Set<String>,
    val search: Boolean,
)

/** All lookups are bound to a specific account and a live Bot directory. No project writes or cwd changes. */
internal class ReferenceAccess(
    private val gateway: NativeGateway,
    private val directory: (ReferenceTarget) -> List<DirectorySession>,
    private val history: suspend (String) -> List<SessionMessage>?,
) {
    private val generation = gateway.authenticationGeneration

    fun rows(target: ReferenceTarget): List<DirectorySession> =
        if (target.valid && generation == gateway.authenticationGeneration) {
            directory(target).filter { it.canReference(target) }
        } else {
            emptyList()
        }

    fun allowed(selection: ReferenceSelection): Boolean {
        val rows = rows(selection.target)
        return selection.canSend(selection.target, rows, rows.mapTo(hashSetOf()) { it.storedSessionId }, true)
    }

    private fun requireReadable(
        target: ReferenceTarget,
        id: String = target.session,
    ) {
        if (rows(target).count { it.storedSessionId == target.key(id) } != 1) throw ReferenceUnavailable()
    }

    private suspend fun members(
        target: ReferenceTarget,
        needed: Set<String>,
    ): Set<String> {
        requireReadable(target)
        val roster = gateway.callProfile(target.profile, "projects.list")
        val project =
            mobileProjects(target.profile, roster).singleOrNull { it.id == target.project && !it.archived }
                ?: throw ReferenceUnavailable()
        val visited = hashSetOf<String>()
        val keys = linkedSetOf<String>()
        var cursor: String? = null
        do {
            currentCoroutineContext().ensureActive()
            requireReadable(target)
            val page = gateway.readProjectSessions(project, cursor)
            keys.addAll(page.ids)
            if (keys.containsAll(needed)) break
            cursor = page.cursor ?: break
            if (!visited.add(cursor)) throw ReferenceUnavailable()
        } while (true)
        requireReadable(target)
        if (target.key(target.session) !in keys) throw ReferenceUnavailable()
        return keys
    }

    private suspend fun searchTool(
        target: ReferenceTarget,
        connection: NativeGatewayConnection,
    ): Boolean {
        requireReadable(target)
        if (connection.contract != NativeChatContract.SessionAuthority) return false
        val info = connection.call("session.info", JSONObject().put("session_id", target.session))
        requireReadable(target)
        return target.hasSessionSearch(info)
    }

    suspend fun options(target: ReferenceTarget): ReferenceOptions {
        val keys = members(target, rows(target).mapTo(hashSetOf()) { it.storedSessionId })
        val search =
            try {
                val connection = gateway.withProfile(target.profile).open(generation, receivePrompts = false)
                try {
                    searchTool(target, connection)
                } finally {
                    connection.close()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is ApiException && error.httpCode == 401) throw error
                false
            }
        requireReadable(target)
        return ReferenceOptions(keys, search)
    }

    suspend fun excerpts(
        target: ReferenceTarget,
        id: String,
    ): List<ReferenceExcerpt> {
        requireReadable(target, id)
        val qualified = target.key(id)
        if (qualified !in members(target, setOf(target.key(target.session), qualified))) throw ReferenceUnavailable()
        return readExcerpts(target, id)
    }

    private suspend fun readExcerpts(
        target: ReferenceTarget,
        id: String,
    ): List<ReferenceExcerpt> {
        requireReadable(target, id)
        val messages = history(target.key(id)) ?: throw ReferenceUnavailable()
        requireReadable(target, id)
        val complete = mutableListOf<ChatMsg>()
        for (row in messages) {
            if (row.truncated || row.isInternalNotification || row.delegationNotice != null) {
                complete += ChatMsg("user", emptyList())
            } else {
                complete += mapHistory(listOf(row))
            }
        }
        return referenceExcerpts(complete)
    }

    suspend fun check(
        selection: ReferenceSelection,
        destination: ReferenceTarget,
        connection: NativeGatewayConnection? = null,
        opening: Boolean = false,
    ) {
        if (selection.target != destination || !allowed(selection)) throw ReferenceUnavailable()
        val keys = (selection.items.map { destination.key(it.id) } + destination.key(destination.session)).toSet()
        val verified = members(destination, keys)
        val search =
            when {
                !selection.needsSearch || opening -> true
                connection != null -> searchTool(destination, connection)
                else -> {
                    val route = gateway.withProfile(destination.profile).open(generation, receivePrompts = false)
                    try {
                        searchTool(destination, route)
                    } finally {
                        route.close()
                    }
                }
            }
        if (!selection.canSend(destination, rows(destination), verified, search)) throw ReferenceUnavailable()
        if (!opening) {
            for (item in selection.items) {
                val excerpt = item.excerpt ?: continue
                if (excerpt !in readExcerpts(destination, item.id)) throw ReferenceUnavailable()
            }
        }
        if (!allowed(selection)) throw ReferenceUnavailable()
    }
}
