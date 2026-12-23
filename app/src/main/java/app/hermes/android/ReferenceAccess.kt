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

internal class ReferenceTail(
    val owner: TaskOwner,
    val source: String,
    val rows: List<SessionMessage> = emptyList(),
    val more: Boolean = true,
) {
    val offset get() = rows.size

    fun prepend(page: HistoryPage): ReferenceTail {
        if (!more || page.hasMore && page.messages.isEmpty()) throw ReferenceUnavailable()
        val combined = page.messages + rows
        val ids = combined.mapNotNull { it.serverId }
        if (ids.zipWithNext().any { (a, b) -> a >= b }) throw ReferenceUnavailable()
        return ReferenceTail(owner, source, combined, page.hasMore)
    }

    fun excerpts(): List<ReferenceExcerpt> {
        val visible =
            rows.flatMap { row ->
                if (row.truncated || row.isInternalNotification || row.delegationNotice != null) {
                    listOf(ChatMsg("user", emptyList()))
                } else {
                    mapHistory(listOf(row))
                }
            }
        return referenceExcerpts(visible)
    }
}

/** Project and source reads are tied to one continuous grant. No session.resume or directory changes. */
internal class ReferenceAccess(
    private val api: Api,
    private val access: TaskAccess,
    private val directory: (ReferenceTarget) -> List<DirectorySession>,
) {
    private val gateway = api.nativeGateway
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

    private inner class Read(
        val target: ReferenceTarget,
    ) {
        val owner = access.owner(target.profile) ?: throw ReferenceUnavailable()
        private val services = api.services
        private val route = services.epochFor(services.rpc("projects.list", target.profile))

        fun ensure(id: String = target.session) {
            if (api.services !== services ||
                route != services.epochFor(services.rpc("projects.list", target.profile)) ||
                !access.retains(owner, id) ||
                !access.retains(owner, target.session)
            ) {
                throw ReferenceUnavailable()
            }
            requireReadable(target)
            if (id != target.session) requireReadable(target, id)
        }

        fun authorize(method: String) {
            ensure()
            val id = target.session.takeIf { method == "session.info" }
            services.requireRead(services.rpc(method, target.profile, id), manual = true)
        }

        suspend fun members(needed: Set<String>): Set<String> {
            authorize("projects.list")
            return gateway.withProfileWorkspace(target.profile, generation) { connection, _ ->
                val roster = connection.call("projects.list", JSONObject(), beforeSend = { authorize("projects.list") })
                ensure()
                val project =
                    mobileProjects(target.profile, roster).singleOrNull { it.id == target.project && !it.archived }
                        ?: throw ReferenceUnavailable()
                val visited = hashSetOf<String>()
                val keys = linkedSetOf<String>()
                var cursor: String? = null
                do {
                    currentCoroutineContext().ensureActive()
                    val params = JSONObject().put("project_id", project.id).put("limit", DIRECTORY_LIMIT).put("cursor", cursor)
                    val result =
                        connection.call(
                            "projects.project_sessions",
                            params,
                            beforeSend = { authorize("projects.project_sessions") },
                        )
                    ensure()
                    val page = mobileProjectSessions(target.profile, project.id, result, cursor)
                    keys.addAll(page.ids)
                    if (keys.containsAll(needed)) break
                    cursor = page.cursor ?: break
                    if (!visited.add(cursor)) throw ReferenceUnavailable()
                } while (true)
                if (target.key(target.session) !in keys) throw ReferenceUnavailable()
                keys
            }
        }

        suspend fun searchTool(connection: NativeGatewayConnection? = null): Boolean {
            authorize("session.info")
            val route = connection ?: gateway.withProfile(target.profile).open(generation, receivePrompts = false)
            try {
                if (route.contract != NativeChatContract.SessionAuthority) return false
                val info =
                    route.call(
                        "session.info",
                        JSONObject().put("session_id", target.session),
                        beforeSend = { authorize("session.info") },
                    )
                ensure()
                return target.hasSessionSearch(info)
            } finally {
                if (connection == null) route.close()
            }
        }

        suspend fun page(
            id: String,
            previous: ReferenceTail?,
        ): ReferenceTail {
            ensure(id)
            val source = target.key(id)
            if (previous != null && (previous.owner != owner || previous.source != source || !previous.more)) {
                throw ReferenceUnavailable()
            }
            val draft = previous ?: ReferenceTail(owner, source)
            val service = services.rest("/api/sessions/$id/messages", profile = target.profile)
            val response =
                api.getSessionMessagesOutcome(id, target.profile, offset = draft.offset, inlineImages = false) {
                    ensure(id)
                    services.requireRead(service, manual = true)
                }
            ensure(id)
            return when (response) {
                is SessionMessagesOutcome.Success -> draft.prepend(HistoryPage(response.messages, response.hasMore))
                SessionMessagesOutcome.Unauthorized -> throw ApiException("请重新登录。", 401)
                is SessionMessagesOutcome.Failure -> throw ReferenceUnavailable()
            }
        }
    }

    suspend fun options(target: ReferenceTarget): ReferenceOptions {
        val source = Read(target)
        val keys = source.members(rows(target).mapTo(hashSetOf()) { it.storedSessionId })
        val search =
            try {
                source.searchTool()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is ApiException && error.httpCode == 401) throw error
                false
            }
        source.ensure()
        return ReferenceOptions(keys, search)
    }

    suspend fun excerpts(
        target: ReferenceTarget,
        id: String,
        previous: ReferenceTail? = null,
    ): ReferenceTail {
        val source = Read(target)
        source.ensure(id)
        val qualified = target.key(id)
        if (qualified !in source.members(setOf(target.key(target.session), qualified))) throw ReferenceUnavailable()
        return source.page(id, previous)
    }

    suspend fun check(
        selection: ReferenceSelection,
        destination: ReferenceTarget,
        connection: NativeGatewayConnection? = null,
        opening: Boolean = false,
    ) {
        if (selection.target != destination || !allowed(selection)) throw ReferenceUnavailable()
        val keys = (selection.items.map { destination.key(it.id) } + destination.key(destination.session)).toSet()
        val source = Read(destination)
        val verified = source.members(keys)
        val search = !selection.needsSearch || opening || source.searchTool(connection)
        if (!selection.canSend(destination, rows(destination), verified, search)) throw ReferenceUnavailable()
        if (!opening) {
            for (item in selection.items) {
                val excerpt = item.excerpt ?: continue
                var tail = source.page(item.id, null)
                while (tail.more && (tail.rows.firstNotNullOfOrNull { it.serverId } ?: throw ReferenceUnavailable()) > excerpt.questionId) {
                    currentCoroutineContext().ensureActive()
                    tail = source.page(item.id, tail)
                }
                if (excerpt !in tail.excerpts()) throw ReferenceUnavailable()
            }
        }
        source.ensure()
        if (!allowed(selection)) throw ReferenceUnavailable()
    }
}
