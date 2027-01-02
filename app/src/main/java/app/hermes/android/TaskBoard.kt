package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Local observations are live. Never replace a real turn or prompt with a remote summary. */
internal fun CommandCenterServerSlice.withObservations(
    observed: CommandCenterServerSlice?,
    permitted: (TaskOwner, String?) -> Boolean,
): CommandCenterServerSlice {
    if (observed == null || serverId != observed.serverId) return this

    fun allowed(
        profile: String?,
        sid: String?,
    ) = profile != null &&
        profile !in observed.deniedProfiles &&
        owners[profile]?.let { it == observed.owners[profile] && permitted(it, sid) } == true
    val active =
        buildSet {
            for (run in runs) {
                if (run.location != null) {
                    add(run.profile to run.sessionId)
                    run.location.historySessionId
                        ?.takeIf(String::isNotBlank)
                        ?.let { add(run.profile to it) }
                }
            }
            for (approval in approvals) {
                if (approval.location != null) {
                    approval.sessionId?.takeIf(String::isNotBlank)?.let { add(approval.profile to it) }
                    approval.location.historySessionId
                        ?.takeIf(String::isNotBlank)
                        ?.let { add(approval.profile to it) }
                }
            }
            for (clarify in clarifications) {
                if (clarify.location != null) {
                    clarify.sessionId?.takeIf(String::isNotBlank)?.let { add(clarify.profile to it) }
                    clarify.location.historySessionId
                        ?.takeIf(String::isNotBlank)
                        ?.let { add(clarify.profile to it) }
                }
            }
        }
    val reports = observed.runs.filter { allowed(it.profile, it.sessionId) && (it.profile to it.sessionId) !in active }
    val reported = reports.mapTo(mutableSetOf()) { it.profile to it.sessionId }
    val remoteSchedules = observed.scheduledResults.filter { allowed(it.profile, it.sessionId) }
    val retainedLocalRuns =
        runs.filter { run ->
            when {
                run.profile in observed.deniedProfiles -> false
                run.location != null -> true
                run.result != null -> true
                (run.profile to run.sessionId) in reported -> false
                run.profile in observed.authoritativeActiveProfiles -> false
                else -> true
            }
        }
    val retainedLocalApprovals =
        approvals.filter { approval ->
            approval.profile !in observed.deniedProfiles &&
                (approval.location != null || approval.profile !in observed.authoritativeApprovalProfiles)
        }
    val retainedLocalClarifications = clarifications.filter { it.profile !in observed.deniedProfiles }
    val retainedLocalSubagents =
        subagents.filter { sub ->
            val prof = sub.ownerProfile
            prof != null && prof !in observed.authoritativeSubagentProfiles && allowed(prof, sub.sessionId)
        }
    val retainedLocalProcesses =
        processes.filter { proc ->
            val prof = proc.ownerProfile
            prof != null && prof !in observed.authoritativeProcessProfiles && allowed(prof, proc.sessionId)
        }
    val retainedLocalSchedules =
        scheduledResults.filter { item ->
            item.profile !in observed.deniedProfiles &&
                item.profile !in observed.authoritativeScheduledProfiles
        }
    val retainedLocalDeliveryErrors = deliveryErrors.filter { it.profile !in observed.deniedProfiles }
    return copy(
        allowedProfiles = allowedProfiles - observed.deniedProfiles,
        runs = retainedLocalRuns + reports,
        approvals =
            (retainedLocalApprovals + observed.approvals.filter { allowed(it.profile, it.sessionId) })
                .distinctBy { Triple(it.profile, it.sessionId, it.requestId) },
        clarifications =
            (retainedLocalClarifications + observed.clarifications.filter { allowed(it.profile, it.sessionId) })
                .distinctBy { Triple(it.profile, it.sessionId, it.requestId) },
        subagents =
            (observed.subagents.filter { allowed(it.ownerProfile, it.sessionId) } + retainedLocalSubagents)
                .distinctBy { Triple(it.ownerProfile, it.sessionId, it.subagentId) },
        parentRuns = observed.parentRuns.filter { (key, _) -> allowed(key.first, key.second) },
        processes =
            (observed.processes.filter { allowed(it.ownerProfile, it.sessionId) } + retainedLocalProcesses)
                .distinctBy { Triple(it.ownerProfile, it.sessionId, it.processId) },
        scheduledResults = (remoteSchedules + retainedLocalSchedules).distinctBy { it.profile to it.sessionId },
        deliveryErrors =
            (retainedLocalDeliveryErrors + observed.deliveryErrors.filter { allowed(it.profile, it.sessionId) })
                .distinctBy { Triple(it.profile, it.sessionId, it.deliveryId) },
        agentLabels = agentLabels + observed.agentLabels,
        serverError = observed.serverError,
    )
}

internal fun mergeObservedSlices(
    previous: CommandCenterServerSlice?,
    fresh: CommandCenterServerSlice,
    owners: Map<String, TaskOwner>,
    allowed: (String, String?) -> Boolean,
): CommandCenterServerSlice {
    if (previous == null ||
        previous.serverId != fresh.serverId ||
        owners.isEmpty() ||
        fresh.owners.isEmpty() ||
        (fresh.allowedProfiles.isEmpty() && fresh.deniedProfiles.isEmpty() && fresh.serverError == "登录状态已变化")
    ) {
        return fresh
    }

    fun retainPrior(
        profile: String?,
        sid: String?,
    ): Boolean =
        profile != null &&
            profile !in fresh.deniedProfiles &&
            owners[profile]?.let { it == previous.owners[profile] && it == fresh.owners[profile] && allowed(profile, sid) } == true

    val freshRunKeys = fresh.runs.mapTo(mutableSetOf()) { it.profile to it.sessionId }
    val priorRuns =
        previous.runs.filter { run ->
            retainPrior(run.profile, run.sessionId) &&
                run.profile !in fresh.authoritativeActiveProfiles &&
                (run.profile to run.sessionId) !in freshRunKeys
        }
    val priorApprovals =
        previous.approvals.filter { approval ->
            retainPrior(approval.profile, approval.sessionId) &&
                approval.profile !in fresh.authoritativeApprovalProfiles
        }
    val priorClarifications =
        previous.clarifications.filter { clarify ->
            retainPrior(clarify.profile, clarify.sessionId) &&
                clarify.profile !in fresh.authoritativeActiveProfiles
        }
    val priorSubagents =
        previous.subagents.filter { sub ->
            retainPrior(sub.ownerProfile, sub.sessionId) &&
                sub.ownerProfile !in fresh.authoritativeSubagentProfiles
        }
    val priorProcesses =
        previous.processes.filter { proc ->
            retainPrior(proc.ownerProfile, proc.sessionId) &&
                proc.ownerProfile !in fresh.authoritativeProcessProfiles
        }
    val priorSchedules =
        previous.scheduledResults.filter { item ->
            retainPrior(item.profile, item.sessionId) &&
                item.profile !in fresh.authoritativeScheduledProfiles
        }
    val priorDeliveryErrors =
        previous.deliveryErrors.filter { err -> retainPrior(err.profile, err.sessionId) }
    val retainedProfiles = previous.allowedProfiles.filterTo(mutableSetOf()) { retainPrior(it, null) }
    return fresh.copy(
        allowedProfiles = fresh.allowedProfiles + retainedProfiles,
        runs = fresh.runs + priorRuns,
        approvals = (fresh.approvals + priorApprovals).distinctBy { Triple(it.profile, it.sessionId, it.requestId) },
        clarifications = (fresh.clarifications + priorClarifications).distinctBy { Triple(it.profile, it.sessionId, it.requestId) },
        subagents = (fresh.subagents + priorSubagents).distinctBy { Triple(it.ownerProfile, it.sessionId, it.subagentId) },
        processes = (fresh.processes + priorProcesses).distinctBy { Triple(it.ownerProfile, it.sessionId, it.processId) },
        scheduledResults = (fresh.scheduledResults + priorSchedules).distinctBy { it.profile to it.sessionId },
        deliveryErrors = (fresh.deliveryErrors + priorDeliveryErrors).distinctBy { Triple(it.profile, it.sessionId, it.deliveryId) },
        agentLabels = previous.agentLabels.filterKeys { retainPrior(it, null) } + fresh.agentLabels,
    )
}

internal fun CommandCenterItem.matchesSelection(original: CommandCenterItem): Boolean {
    if (id != original.id ||
        category != original.category ||
        source.prompt !== original.source.prompt ||
        expired ||
        (expiresAtEpochMs != null && expiresAtEpochMs <= System.currentTimeMillis())
    ) {
        return false
    }
    val currentSchedule = source.schedule
    val expectedSchedule = original.source.schedule
    return if (currentSchedule != null && expectedSchedule != null) {
        source.copy(schedule = null) == original.source.copy(schedule = null) &&
            currentSchedule.matchesVerifiedSchedule(expectedSchedule, requireSameUnread = true)
    } else {
        source == original.source
    }
}

internal fun CommandCenterServerSlice.replaceRead(
    previous: RoutinesInboxItem,
    current: RoutinesInboxItem,
): CommandCenterServerSlice =
    copy(
        scheduledResults =
            scheduledResults.map { item ->
                if (item == previous || item.matchesVerifiedSchedule(previous, requireSameUnread = true)) current else item
            },
    )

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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val revision = dashboard.credentialRevision
    private val account = dashboard.account
    private val lastObservedByServer = HashMap<String, CommandCenterServerSlice>()
    val valid: Boolean get() = access.active && dashboard.account === account && revision == dashboard.credentialRevision

    private fun retained(
        server: DashboardServer,
        api: Api,
        key: String,
        generation: Long,
    ): Boolean =
        valid &&
            server in dashboard.servers &&
            server.origin == api.origin &&
            api.taskAccountKey() == key &&
            api.nativeGateway.authenticationGeneration == generation

    private fun server(owner: TaskOwner): DashboardServer? =
        dashboard.servers.singleOrNull {
            it.originKey == owner.server &&
                it.origin != primary.origin &&
                it != dashboard.selected &&
                valid &&
                owner.peerRevision == revision &&
                owner.login == uiAuth
        }

    fun permits(source: CommandCenterSource): Boolean {
        val owner = source.owner ?: return false
        if (!valid || source.profile != owner.profile || source.serverId != owner.server) return false
        return if (owner.peerRevision == null) {
            access.retains(owner, source.sessionId?.takeIf(String::isNotBlank)) &&
                (source.location == null || access.resolve(source.location, sameTurn = true) != null)
        } else {
            server(owner) != null
        }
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
        val loader =
            CommandCenterGatewayLoader(
                rpc = { _, profile, method, input ->
                    val sid = input.opt("session_id") as? String
                    if (!allowed(profile, sid)) throw NativeTurnUnconfirmed()
                    dispatchCommandCenterLoaderRpc(
                        profile,
                        method,
                        input,
                        callProfile = { bot, name, args -> gateway.callProfile(bot, name, args) },
                        callParityTool = { bot, name, args ->
                            gateway.callParityTool(bot, name, args) { if (!allowed(profile, sid)) throw NativeTurnUnconfirmed() }
                        },
                    ).also { if (!allowed(profile, sid)) throw NativeTurnUnconfirmed() }
                },
                authGeneration = { gateway.authenticationGeneration },
                allowed = allowed,
            )
        val loaded = loader.loadServerSlice(id, label, owners.keys, active, labels)
        return if (loaded.allowedProfiles.isEmpty() && loaded.deniedProfiles.isEmpty() && loaded.serverError == "登录状态已变化") {
            loaded
        } else {
            loaded.copy(owners = owners)
        }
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
        val active =
            buildMap<String, MutableList<String>> {
                fun record(
                    profile: String,
                    sid: String?,
                ) {
                    if (profile in primaryOwners && !sid.isNullOrBlank()) {
                        getOrPut(profile) { mutableListOf() }.add(sid)
                    }
                }
                local.runs.filter { it.result == null }.forEach { record(it.profile, it.sessionId) }
                local.approvals.forEach { record(it.profile, it.sessionId) }
                local.clarifications.forEach { record(it.profile, it.sessionId) }
                local.scheduledResults.filter { it.running }.forEach { record(it.profile, it.sessionId) }
            }.mapValues { (_, ids) -> ids.distinct() }
        if (primaryOwners.isNotEmpty()) {
            val allowPrimary: (String, String?) -> Boolean = { profile, sid ->
                valid && primaryOwners[profile]?.let { access.retains(it, sid) } == true
            }
            val result = read(primary, local.serverId, local.serverLabel, primaryOwners, active, verified, allowPrimary)
            if (!valid) return
            if (result.owners.isEmpty()) {
                lastObservedByServer.remove(local.serverId)
                publish(result)
                return
            }
            val merged = mergeObservedSlices(lastObservedByServer[local.serverId], result, primaryOwners, allowPrimary)
            lastObservedByServer[local.serverId] = merged
            val parents =
                buildSet<Pair<String, String>> {
                    for (child in merged.subagents) child.ownerProfile?.let { add(it to child.sessionId) }
                    for (process in merged.processes) process.ownerProfile?.let { add(it to process.sessionId) }
                }.mapNotNull { key -> access.locate(key.first, key.second)?.let { key to it } }.toMap()
            publish(merged.copy(parentRuns = parents))
        } else {
            lastObservedByServer.remove(local.serverId)
            publish(CommandCenterServerSlice(local.serverId, local.serverLabel, emptySet(), serverError = "尚未核对 Bot 权限。显示获准的本机记录。"))
        }
        if (onlyOwner != null) return
        val peers = dashboard.servers.filter { it.origin != primary.origin && it != dashboard.selected }
        for (peer in peers) {
            if (!valid) return
            val user = withContext(ioDispatcher) { dashboard.savedServerCredentialUserId(peer) } ?: continue
            if (!valid) return
            val label = dashboard.label(peer)?.takeIf(String::isNotBlank) ?: peer.origin.host
            val distinct = if (peers.size > 1 || label == local.serverLabel) "$label · ${peer.originKey.trimEnd('/')}" else label
            val result =
                try {
                    dashboard.withSavedPeerApi(peer.originKey) { api ->
                        val key = api.taskAccountKey() ?: throw NativeTurnUnconfirmed()
                        val gen = api.nativeGateway.authenticationGeneration
                        if (api.identity?.userId != user || !retained(peer, api, key, gen)) throw NativeTurnUnconfirmed()
                        val profiles =
                            api.nativeGateway
                                .profileDirectory()
                                .profiles
                                .toSet()
                        if (profiles.isEmpty()) throw NativeTurnUnconfirmed()
                        val owners =
                            profiles.associateWith { profile ->
                                TaskOwner(peer.originKey, key, uiAuth, gen, profile, revision.toLong(), 0L to 0L, revision)
                            }
                        val allowPeer: (String, String?) -> Boolean = { profile, _ ->
                            profile in profiles && retained(peer, api, key, gen)
                        }
                        val remote = read(api, peer.originKey, distinct, owners, emptyMap(), emptyMap(), allowPeer)
                        if (!retained(peer, api, key, gen) || remote.owners.isEmpty()) throw NativeTurnUnconfirmed()
                        mergeObservedSlices(lastObservedByServer[peer.originKey], remote, owners, allowPeer).also {
                            lastObservedByServer[peer.originKey] = it
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val transient =
                        failure is java.io.IOException ||
                            (
                                failure is ApiException &&
                                    failure.httpCode !in setOf(401, 403) &&
                                    (failure.httpCode == 0 || failure.httpCode == 408 || failure.httpCode == 429 || failure.httpCode >= 500)
                            )
                    val message =
                        when {
                            failure is ApiException && failure.httpCode == 401 -> "登录已过期。请重新登录。"
                            failure is ApiException && failure.httpCode == 403 -> "无权读取。请核对账号。"
                            failure is java.net.UnknownHostException -> "找不到服务器地址。请检查网络。"
                            failure is java.net.SocketTimeoutException -> "读取超时。请稍后刷新。"
                            else -> "暂时无法核对。请检查连接后刷新。"
                        }
                    val sameSavedUser =
                        transient &&
                            valid &&
                            peer in dashboard.servers &&
                            withContext(ioDispatcher) { dashboard.savedServerCredentialUserId(peer) } == user
                    if (!valid) return
                    if (sameSavedUser && peer in dashboard.servers) {
                        val prior =
                            lastObservedByServer[peer.originKey]?.takeIf { slice ->
                                slice.owners.isNotEmpty() &&
                                    slice.owners.values.all { owner ->
                                        owner.peerRevision == revision && owner.login == uiAuth && owner.server == peer.originKey
                                    }
                            }
                        prior?.copy(serverLabel = distinct, serverError = message)
                            ?: CommandCenterServerSlice(peer.originKey, distinct, emptySet(), serverError = message)
                    } else {
                        lastObservedByServer.remove(peer.originKey)
                        CommandCenterServerSlice(peer.originKey, distinct, emptySet(), serverError = message)
                    }
                }
            if (!valid) return
            publish(result)
        }
    }

    suspend fun enterPeer(
        source: CommandCenterSource,
        stillViewing: () -> Boolean,
    ): String? {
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

            fun current() =
                authorized() &&
                    owner.matches(api, revision) &&
                    retained(target, api, owner.account, generation)
            if (!current() || owner.profile !in api.nativeGateway.profileDirectory().profiles || !current()) {
                throw NativeTurnUnconfirmed()
            }
            block(api, ::current)
        }
    }

    suspend fun validateContinuation(
        source: CommandCenterSource,
        retained: () -> Boolean,
    ) {
        val expected = source.schedule ?: throw NativeTurnUnconfirmed()
        if (expected.running ||
            expected.sessionId != source.sessionId ||
            expected.profile != source.profile ||
            source.owner?.peerRevision != null ||
            !permits(source) ||
            !retained()
        ) {
            throw NativeTurnUnconfirmed()
        }
        val fresh = sprint.routinesInbox.list(source.profile, 200)
        val current = fresh.items.singleOrNull { it.sessionId == expected.sessionId }
        if (fresh.error != null ||
            !retained() ||
            !permits(source) ||
            current == null ||
            current.running ||
            !expected.matchesVerifiedSchedule(current, requireSameUnread = false) ||
            !sprint.routinesInbox.canContinue(source.profile, expected.sessionId)
        ) {
            throw NativeTurnUnconfirmed()
        }
        sprint.routinesSnapshots[source.profile] = fresh
    }

    suspend fun markSchedule(
        source: CommandCenterSource,
        read: Boolean,
        stillViewing: () -> Boolean,
    ): RoutinesInboxItem =
        withService(source, stillViewing) { api, retained ->
            val expected = source.schedule ?: throw NativeTurnUnconfirmed()
            if (expected.running ||
                expected.sessionId != source.sessionId ||
                expected.profile != source.profile ||
                expected.unread != read
            ) {
                throw NativeTurnUnconfirmed()
            }
            val client =
                if (api === primary) {
                    sprint.routinesInbox
                } else {
                    api.routinesInbox(requireNotNull(api.taskAccountKey()), GatewayCapabilityCache()).also {
                        it.retainProfiles(setOf(source.profile))
                    }
                }
            val fresh = client.list(source.profile, 200)
            val current = fresh.items.singleOrNull { it.sessionId == expected.sessionId }
            if (fresh.error != null ||
                !retained() ||
                current == null ||
                current.running ||
                !expected.matchesVerifiedSchedule(current, requireSameUnread = true)
            ) {
                throw NativeTurnUnconfirmed()
            }
            val updated = client.markRead(source.profile, expected.sessionId, read, current, retained)
            if (!retained()) throw NativeTurnUnconfirmed()
            if (api === primary) sprint.routinesSnapshots[source.profile] = client.cachedSnapshot(source.profile)
            lastObservedByServer[source.serverId]?.let { prior ->
                lastObservedByServer[source.serverId] = prior.replaceRead(expected, updated)
            }
            updated
        }

    /** A remote execution summary has no execution generation. Only exact children/records are actionable. */
    suspend fun stopChild(
        item: CommandCenterItem,
        stillViewing: () -> Boolean,
    ): TaskReceipt =
        withService(item.source, stillViewing) { api, retained ->
            val source = item.source
            val profile = source.profile
            val sid = source.sessionId?.takeIf(String::isNotBlank) ?: throw NativeTurnUnconfirmed()
            val route = api.services.routeEpoch
            val tools =
                SubagentControlClient { bot, method, input, verifySelection ->
                    if (bot != profile ||
                        input.opt("session_id") != sid ||
                        method !in setOf("process.list", "process.kill", "subagent.list", "subagent.interrupt")
                    ) {
                        throw NativeTurnUnconfirmed()
                    }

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
                    if (selected.ownerProfile != profile ||
                        selected.sessionId != sid ||
                        source.subagentId != selected.subagentId ||
                        source.processId != null
                    ) {
                        throw NativeTurnUnconfirmed()
                    }
                    val same = tools.listChildren(profile, sid).singleOrNull { it.matchesSummary(selected) }
                    if (same == null) {
                        TaskReceipt.Refused("子代理已变化。请刷新任务。")
                    } else if (tools
                            .guarded(
                                if (source.owner?.peerRevision == null) sprint.retainChild(profile, same) else retained,
                            ).forChild(same)
                            .interruptSubagent(profile, sid, selected.subagentId)
                            .found
                    ) {
                        TaskReceipt.Acknowledged("停止请求已送达。请等待子代理结束。")
                    } else {
                        TaskReceipt.Refused("未找到此子代理。请刷新核对。")
                    }
                }
                CommandCenterCategory.BACKGROUND_PROCESS -> {
                    val selected = source.process ?: throw NativeTurnUnconfirmed()
                    if (selected.ownerProfile != profile ||
                        selected.sessionId != sid ||
                        source.processId != selected.processId ||
                        source.subagentId != null
                    ) {
                        throw NativeTurnUnconfirmed()
                    }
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
