package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Local observations are live. Never replace a real turn or prompt with a remote summary. */
internal fun CommandCenterServerSlice.withObservations(
    observed: CommandCenterServerSlice?,
    permitted: (TaskOwner, String?) -> Boolean,
): CommandCenterServerSlice {
    if (observed == null || serverId != observed.serverId) return this
    fun allowed(profile: String?, sid: String?) = profile != null &&
        owners[profile]?.let { it == observed.owners[profile] && permitted(it, sid) } == true
    val active = runs.filter { it.location != null }.mapTo(mutableSetOf()) { it.profile to it.sessionId }
    val reports = observed.runs.filter { allowed(it.profile, it.sessionId) && (it.profile to it.sessionId) !in active }
    val reported = reports.mapTo(mutableSetOf()) { it.profile to it.sessionId }
    val remoteSchedules = observed.scheduledResults.filter { allowed(it.profile, it.sessionId) }
    return copy(
        runs = runs.filterNot { it.location == null && it.result == null && (it.profile to it.sessionId) in reported } + reports,
        approvals = (approvals + observed.approvals.filter { allowed(it.profile, it.sessionId) })
            .distinctBy { Triple(it.profile, it.sessionId, it.requestId) },
        clarifications = (clarifications + observed.clarifications.filter { allowed(it.profile, it.sessionId) })
            .distinctBy { Triple(it.profile, it.sessionId, it.requestId) },
        subagents = observed.subagents.filter { allowed(it.ownerProfile, it.sessionId) },
        parentRuns = observed.parentRuns.filter { (key, _) -> allowed(key.first, key.second) },
        processes = observed.processes.filter { allowed(it.ownerProfile, it.sessionId) },
        scheduledResults = (remoteSchedules + scheduledResults).distinctBy { it.profile to it.sessionId },
        deliveryErrors = deliveryErrors + observed.deliveryErrors.filter { allowed(it.profile, it.sessionId) },
        agentLabels = observed.agentLabels,
        serverError = observed.serverError,
    )
}

internal fun CommandCenterItem.matchesSelection(original: CommandCenterItem): Boolean =
    id == original.id && category == original.category && source == original.source &&
        source.prompt === original.source.prompt && !expired &&
        (expiresAtEpochMs == null || expiresAtEpochMs > System.currentTimeMillis())

internal fun CommandCenterServerSlice.replaceRead(
    previous: RoutinesInboxItem,
    current: RoutinesInboxItem,
): CommandCenterServerSlice = copy(scheduledResults = scheduledResults.map { if (it == previous) current else it })

internal data class TaskDestination(
    val owner: TaskOwner,
    val sessionId: String,
    val scheduled: Boolean,
)

/** Scope a peer read/write to the exact saved account. An HTTP origin includes any path prefix. */
internal class TaskBoard(
    private val primary: Api,
    private val dashboard: DashboardSessions,
    private val access: TaskAccess,
    private val sprint: SprintWorkspaceController,
    private val uiAuth: Int,
) {
    private val revision = dashboard.credentialRevision
    private val account = dashboard.account
    val valid: Boolean get() = access.active && dashboard.account === account && revision == dashboard.credentialRevision

    private fun retained(server: DashboardServer, api: Api, key: String, generation: Long): Boolean =
        valid && server in dashboard.servers && server.origin == api.origin &&
            api.taskAccountKey() == key && api.nativeGateway.authenticationGeneration == generation

    private fun server(owner: TaskOwner): DashboardServer? = dashboard.servers.singleOrNull {
        it.originKey == owner.server && it.origin != primary.origin && it != dashboard.selected &&
            valid && owner.peerRevision == revision && owner.login == uiAuth
    }

    fun permits(source: CommandCenterSource): Boolean {
        val owner = source.owner ?: return false
        if (!valid || source.profile != owner.profile || source.serverId != owner.server) return false
        return if (owner.peerRevision == null) {
            access.retains(owner, source.sessionId?.takeIf(String::isNotBlank)) &&
                (source.location == null || access.resolve(source.location, sameTurn = true) != null)
        } else server(owner) != null
    }

    private suspend fun read(
        api: Api,
        id: String,
        label: String,
        owners: Map<String, TaskOwner>,
        active: Map<String, List<String>>,
        labels: Map<String, String>,
        allowed: (String, String?) -> Boolean,
    ): CommandCenterServerSlice {
        val gateway = api.nativeGateway
        val loader = CommandCenterGatewayLoader(
            rpc = { _, profile, method, input ->
                val sid = input.opt("session_id") as? String
                if (!allowed(profile, sid)) throw NativeTurnUnconfirmed()
                dispatchCommandCenterLoaderRpc(
                    profile, method, input,
                    callProfile = { bot, name, args -> gateway.callProfile(bot, name, args) },
                    callParityTool = { bot, name, args ->
                        gateway.callParityTool(bot, name, args) { if (!allowed(profile, sid)) throw NativeTurnUnconfirmed() }
                    },
                ).also { if (!allowed(profile, sid)) throw NativeTurnUnconfirmed() }
            },
            authGeneration = { gateway.authenticationGeneration },
            allowed = allowed,
        )
        return loader.loadServerSlice(id, label, owners.keys, active, labels).copy(owners = owners)
    }

    suspend fun refresh(
        local: CommandCenterServerSlice,
        verified: Map<String, String>,
        onlyOwner: TaskOwner? = null,
        publish: (CommandCenterServerSlice) -> Unit,
    ) {
        if (onlyOwner != null && (!access.retains(onlyOwner) || local.serverId != onlyOwner.server)) {
            throw NativeTurnUnconfirmed()
        }
        val primaryOwners = local.owners.filter { (profile, owner) -> profile in verified && (onlyOwner == null || onlyOwner == owner) }
        val active = local.runs.filter { it.profile in primaryOwners && it.result == null && it.sessionId.isNotBlank() }
            .groupBy({ it.profile }, { it.sessionId })
        if (primaryOwners.isNotEmpty()) {
            val result = read(primary, local.serverId, local.serverLabel, primaryOwners, active, verified) { profile, sid ->
                valid && primaryOwners[profile]?.let { access.retains(it, sid) } == true
            }
            if (!valid) return
            val parents = buildSet<Pair<String, String>> {
                for (child in result.subagents) child.ownerProfile?.let { add(it to child.sessionId) }
                for (process in result.processes) process.ownerProfile?.let { add(it to process.sessionId) }
            }.mapNotNull { key -> access.locate(key.first, key.second)?.let { key to it } }.toMap()
            publish(result.copy(parentRuns = parents))
        } else {
            publish(CommandCenterServerSlice(local.serverId, local.serverLabel, emptySet(), serverError = "尚未核对 Bot 权限。显示获准的本机记录。"))
        }
        if (onlyOwner != null) return
        val peers = dashboard.servers.filter { it.origin != primary.origin && it != dashboard.selected }
        for (peer in peers) {
            if (!valid) return
            val user = dashboard.savedServerCredentialUserId(peer) ?: continue
            val label = dashboard.label(peer)?.takeIf(String::isNotBlank) ?: peer.origin.host
            val distinct = if (peers.size > 1 || label == local.serverLabel) "$label · ${peer.originKey.trimEnd('/')}" else label
            val result = try {
                dashboard.withSavedPeerApi(peer.originKey) { api ->
                    val key = api.taskAccountKey() ?: throw NativeTurnUnconfirmed()
                    val gen = api.nativeGateway.authenticationGeneration
                    if (api.identity?.userId != user || !retained(peer, api, key, gen)) throw NativeTurnUnconfirmed()
                    val profiles = api.nativeGateway.profileDirectory().profiles.toSet()
                    if (profiles.isEmpty()) throw NativeTurnUnconfirmed()
                    val owners = profiles.associateWith { profile ->
                        TaskOwner(peer.originKey, key, uiAuth, gen, profile, revision.toLong(), 0L to 0L, revision)
                    }
                    val remote = read(api, peer.originKey, distinct, owners, emptyMap(), emptyMap()) { profile, _ ->
                        profile in profiles && retained(peer, api, key, gen)
                    }
                    if (!retained(peer, api, key, gen)) throw NativeTurnUnconfirmed()
                    remote
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val message = when {
                    failure is ApiException && failure.httpCode == 401 -> "登录已过期。请重新登录。"
                    failure is ApiException && failure.httpCode == 403 -> "无权读取。请核对账号。"
                    failure is java.net.UnknownHostException -> "找不到服务器地址。请检查网络。"
                    failure is java.net.SocketTimeoutException -> "读取超时。请稍后刷新。"
                    else -> "暂时无法核对。请检查连接后刷新。"
                }
                CommandCenterServerSlice(peer.originKey, distinct, emptySet(), serverError = message)
            }
            if (!valid) return
            publish(result)
        }
    }

    suspend fun enterPeer(source: CommandCenterSource, stillViewing: () -> Boolean): String? {
        val owner = source.owner ?: throw NativeTurnUnconfirmed()
        val target = server(owner) ?: throw NativeTurnUnconfirmed()
        val sid = source.sessionId?.takeIf(String::isNotBlank) ?: throw NativeTurnUnconfirmed()
        return dashboard.switchToTask(target, TaskDestination(owner, sid, source.schedule != null)) {
            stillViewing() && permits(source)
        }
    }

    /** Re-open only this exact identity. Require fresh profile authorization before any remote mutation. */
    private suspend fun <T> withService(
        source: CommandCenterSource,
        stillViewing: () -> Boolean,
        block: suspend (Api, () -> Boolean) -> T,
    ): T {
        val owner = source.owner ?: throw NativeTurnUnconfirmed()
        val route = access.routeEpoch
        fun authorized() = route == access.routeEpoch && permits(source) && stillViewing()
        if (!authorized()) throw NativeTurnUnconfirmed()
        if (owner.peerRevision == null) return block(primary, ::authorized)
        val target = server(owner) ?: throw NativeTurnUnconfirmed()
        return dashboard.withSavedPeerApi(owner.server) { api ->
            val generation = api.nativeGateway.authenticationGeneration
            fun current() = authorized() && owner.matches(api, revision) &&
                retained(target, api, owner.account, generation)
            if (!current() || owner.profile !in api.nativeGateway.profileDirectory().profiles || !current()) {
                throw NativeTurnUnconfirmed()
            }
            block(api, ::current)
        }
    }

    suspend fun validateContinuation(source: CommandCenterSource, retained: () -> Boolean) {
        val expected = source.schedule ?: throw NativeTurnUnconfirmed()
        if (expected.running || source.owner?.peerRevision != null || !permits(source) || !retained()) throw NativeTurnUnconfirmed()
        val fresh = sprint.routinesInbox.list(source.profile, 200)
        if (fresh.error != null || !retained() || !permits(source) ||
            fresh.items.singleOrNull { it.sessionId == source.sessionId } != expected ||
            !sprint.routinesInbox.canContinue(source.profile, expected.sessionId)
        ) throw NativeTurnUnconfirmed()
        sprint.routinesSnapshots[source.profile] = fresh
    }

    suspend fun markSchedule(
        source: CommandCenterSource,
        read: Boolean,
        stillViewing: () -> Boolean,
    ): RoutinesInboxItem = withService(source, stillViewing) { api, retained ->
        val expected = source.schedule ?: throw NativeTurnUnconfirmed()
        if (expected.sessionId != source.sessionId || expected.profile != source.profile || expected.unread != read) {
            throw NativeTurnUnconfirmed()
        }
        val client = if (api === primary) sprint.routinesInbox else {
            api.routinesInbox(requireNotNull(api.taskAccountKey()), GatewayCapabilityCache()).also {
                it.retainProfiles(setOf(source.profile))
            }
        }
        val fresh = client.list(source.profile, 200)
        if (fresh.error != null || !retained() || fresh.items.singleOrNull { it.sessionId == expected.sessionId } != expected) {
            throw NativeTurnUnconfirmed()
        }
        val updated = client.markRead(source.profile, expected.sessionId, read, expected, retained)
        if (!retained()) throw NativeTurnUnconfirmed()
        if (api === primary) sprint.routinesSnapshots[source.profile] = client.cachedSnapshot(source.profile)
        updated
    }

    /** A remote execution summary has no execution generation. Only exact children/records are actionable. */
    suspend fun stopChild(
        item: CommandCenterItem,
        stillViewing: () -> Boolean,
    ): TaskReceipt = withService(item.source, stillViewing) { api, retained ->
        val source = item.source
        val profile = source.profile
        val sid = source.sessionId?.takeIf(String::isNotBlank) ?: throw NativeTurnUnconfirmed()
        val route = api.services.routeEpoch
        val tools = SubagentControlClient { bot, method, input, verifySelection ->
            if (bot != profile || input.opt("session_id") != sid ||
                method !in setOf("process.list", "process.kill", "subagent.list", "subagent.interrupt")
            ) throw NativeTurnUnconfirmed()
            fun checkTarget() {
                verifySelection()
                if (!retained() || api.services.routeEpoch != route || !api.services.canAttemptTask(bot, sid, method)) {
                    throw NativeTurnUnconfirmed()
                }
            }
            checkTarget()
            api.nativeGateway.callParityTool(bot, method, input, ::checkTarget).also { checkTarget() }
        }
        when (item.category) {
            CommandCenterCategory.SUBAGENT -> {
                val selected = source.child ?: throw NativeTurnUnconfirmed()
                if (selected.ownerProfile != profile || selected.sessionId != sid || source.subagentId != selected.subagentId ||
                    source.processId != null
                ) throw NativeTurnUnconfirmed()
                val same = tools.listChildren(profile, sid).singleOrNull { it.matchesSummary(selected) }
                if (same == null) {
                    TaskReceipt.Refused("子代理已变化。请刷新任务。")
                } else if (tools.guarded(
                        if (source.owner?.peerRevision == null) sprint.retainChild(profile, same) else retained,
                    ).forChild(same).interruptSubagent(profile, sid, selected.subagentId).found
                ) {
                    TaskReceipt.Acknowledged("停止请求已送达。请等待子代理结束。")
                } else TaskReceipt.Refused("未找到此子代理。请刷新核对。")
            }
            CommandCenterCategory.BACKGROUND_PROCESS -> {
                val selected = source.process ?: throw NativeTurnUnconfirmed()
                if (selected.ownerProfile != profile || selected.sessionId != sid || source.processId != selected.processId ||
                    source.subagentId != null
                ) throw NativeTurnUnconfirmed()
                val result = tools.killSelectedProcesses(profile, sid, listOf(selected), retained)
                when {
                    result.killed == 1 -> TaskReceipt.Completed("该进程已结束。")
                    result.alreadyExited == 1 -> TaskReceipt.Completed("该进程已退出。")
                    else -> TaskReceipt.Unconfirmed("未确认结束。请刷新进程状态。")
                }
            }
            else -> TaskReceipt.Refused("无法核对执行轮次。请进入原对话查看。")
        }
    }
}
