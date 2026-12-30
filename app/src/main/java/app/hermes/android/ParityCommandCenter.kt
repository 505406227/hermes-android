package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal class CommandCenterReadStateStore(
    private val prefs: SharedPreferences,
) {
    fun markedReadIds(): Set<String> = readSet(KEY_READ)

    fun markedUnreadIds(): Set<String> = readSet(KEY_UNREAD)

    fun setRead(
        itemId: String,
        read: Boolean,
    ): Pair<Set<String>, Set<String>> {
        val clean = itemId.trim()
        if (clean.isEmpty()) return markedReadIds() to markedUnreadIds()
        val nextRead = markedReadIds().toMutableSet()
        val nextUnread = markedUnreadIds().toMutableSet()
        if (read) {
            nextRead.add(clean)
            nextUnread.remove(clean)
        } else {
            nextRead.remove(clean)
            nextUnread.add(clean)
        }
        val cappedRead = nextRead.toList().takeLast(200).toSet()
        val cappedUnread = nextUnread.toList().takeLast(200).toSet()
        prefs
            .edit()
            .putString(KEY_READ, JSONArray(cappedRead.toList()).toString())
            .putString(KEY_UNREAD, JSONArray(cappedUnread.toList()).toString())
            .apply()
        return cappedRead to cappedUnread
    }

    private fun readSet(key: String): Set<String> {
        val raw = prefs.getString(key, null) ?: return emptySet()
        return runCatching {
            val arr = JSONArray(raw)
            buildSet {
                for (i in 0 until arr.length()) {
                    (arr.opt(i) as? String)?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
                }
            }
        }.getOrDefault(emptySet())
    }

    companion object {
        private const val KEY_READ = "command_center.marked_read.v1"
        private const val KEY_UNREAD = "command_center.marked_unread.v1"
    }
}

internal data class CommandCenterServerTarget(
    val serverId: String,
    val serverLabel: String,
    val allowedProfiles: Set<String>,
    val activeSessionIdsByProfile: Map<String, List<String>> = emptyMap(),
    val agentLabels: Map<String, String> = emptyMap(),
    val localRuns: List<CommandCenterRunInput> = emptyList(),
    val localApprovals: List<CommandCenterApprovalInput> = emptyList(),
    val localClarifications: List<CommandCenterClarifyInput> = emptyList(),
    val localScheduledResults: List<RoutinesInboxItem> = emptyList(),
    val localDeliveryErrors: List<CommandCenterDeliveryErrorInput> = emptyList(),
)

internal suspend fun dispatchCommandCenterLoaderRpc(
    profile: String,
    method: String,
    params: JSONObject,
    callProfile: suspend (profile: String, method: String, params: JSONObject) -> JSONObject,
    callParityTool: suspend (profile: String, method: String, params: JSONObject) -> JSONObject,
): JSONObject =
    when (method) {
        "inbox.list" -> callProfile(profile, "inbox.list", params)
        "subagent.roster", "session.active_list" -> callProfile(profile, method, JSONObject())
        else -> callParityTool(profile, method, params)
    }

internal suspend fun syncCommandCenterScheduledRead(
    isPrimaryServer: Boolean,
    read: Boolean,
    hasLocalRoutine: Boolean,
    markLocalRoutineRead: suspend () -> Unit,
    callPrimaryInboxRead: suspend (Boolean) -> Unit,
    callPeerInboxRead: suspend (Boolean) -> Unit,
) {
    when {
        isPrimaryServer && read && hasLocalRoutine -> markLocalRoutineRead()
        isPrimaryServer -> callPrimaryInboxRead(read)
        else -> callPeerInboxRead(read)
    }
}

internal sealed interface CommandCenterActionRoute {
    data class OpenPrimarySession(
        val profile: String,
        val sessionId: String,
    ) : CommandCenterActionRoute

    data class SwitchPeerServer(
        val serverOriginKey: String,
        val serverLabel: String,
        val profile: String,
        val sessionId: String?,
    ) : CommandCenterActionRoute

    data class StopPrimarySubagent(
        val profile: String,
        val sessionId: String,
        val subagentId: String,
    ) : CommandCenterActionRoute

    data class StopPrimaryProcess(
        val profile: String,
        val sessionId: String,
        val processId: String,
    ) : CommandCenterActionRoute

    data class StopPrimaryTurn(
        val item: CommandCenterItem,
    ) : CommandCenterActionRoute

    data class StopPeerSubagent(
        val serverOriginKey: String,
        val profile: String,
        val sessionId: String,
        val subagentId: String,
    ) : CommandCenterActionRoute

    data class StopPeerProcess(
        val serverOriginKey: String,
        val profile: String,
        val sessionId: String,
        val processId: String,
    ) : CommandCenterActionRoute

    data class SwitchPeerBeforeStop(
        val serverOriginKey: String,
        val serverLabel: String,
    ) : CommandCenterActionRoute

    data object OpenArtifacts : CommandCenterActionRoute

    data class MarkRead(
        val item: CommandCenterItem,
        val read: Boolean,
        val isPrimaryServer: Boolean,
    ) : CommandCenterActionRoute

    data object NoOp : CommandCenterActionRoute
}

internal fun resolveCommandCenterActionTarget(
    action: CommandCenterAction,
    primaryServerId: String,
    activeProfile: String,
): CommandCenterActionRoute {
    val src = action.item.source
    if (src.serverId.isBlank() ||
        !nativeProfileName.matches(src.profile) ||
        src.profile in setOf("current", "all") ||
        action.item.expired
    ) {
        return CommandCenterActionRoute.NoOp
    }
    val isPrimary = src.serverId.trimEnd('/') == primaryServerId.trimEnd('/')
    val targetProfile = src.profile
    val sid = src.sessionId?.takeIf { it.isNotBlank() && it == it.trim() && !it.any(Char::isISOControl) }
    val label = src.serverLabel.ifBlank { src.serverId }
    return when (action) {
        is CommandCenterAction.JumpToSource,
        is CommandCenterAction.ApproveOrRespond,
        is CommandCenterAction.ContinueTask,
        is CommandCenterAction.ModifyTask,
        -> {
            if (!isPrimary) {
                CommandCenterActionRoute.SwitchPeerServer(
                    serverOriginKey = src.serverId,
                    serverLabel = label,
                    profile = targetProfile,
                    sessionId = sid,
                )
            } else if (sid != null) {
                CommandCenterActionRoute.OpenPrimarySession(profile = targetProfile, sessionId = sid)
            } else {
                CommandCenterActionRoute.NoOp
            }
        }
        is CommandCenterAction.StopTask -> {
            if (sid == null || !action.item.isActive || src.jobId != null) return CommandCenterActionRoute.NoOp
            val subId = src.subagentId?.takeIf { it.isNotBlank() && it == it.trim() }
            val procId = src.processId?.takeIf { it.isNotBlank() && it == it.trim() }
            when {
                action.item.category == CommandCenterCategory.SUBAGENT && subId != null && src.processId == null ->
                    if (isPrimary) {
                        CommandCenterActionRoute.StopPrimarySubagent(targetProfile, sid, subId)
                    } else {
                        CommandCenterActionRoute.StopPeerSubagent(src.serverId, targetProfile, sid, subId)
                    }
                action.item.category == CommandCenterCategory.BACKGROUND_PROCESS && procId != null && src.subagentId == null ->
                    if (isPrimary) {
                        CommandCenterActionRoute.StopPrimaryProcess(targetProfile, sid, procId)
                    } else {
                        CommandCenterActionRoute.StopPeerProcess(src.serverId, targetProfile, sid, procId)
                    }
                action.item.category == CommandCenterCategory.ACTIVE_RUN && src.subagentId == null && src.processId == null ->
                    if (isPrimary) {
                        CommandCenterActionRoute.StopPrimaryTurn(action.item)
                    } else {
                        CommandCenterActionRoute.SwitchPeerBeforeStop(src.serverId, label)
                    }
                else -> CommandCenterActionRoute.NoOp
            }
        }
        is CommandCenterAction.OpenArtifacts -> CommandCenterActionRoute.OpenArtifacts
        is CommandCenterAction.MarkRead -> CommandCenterActionRoute.MarkRead(action.item, action.read, isPrimary)
    }
}

internal suspend fun loadAndAggregateCommandCenter(
    loader: CommandCenterGatewayLoader,
    targets: List<CommandCenterServerTarget>,
    markedReadIds: Set<String> = emptySet(),
    markedUnreadIds: Set<String> = emptySet(),
    nowEpochMs: Long = System.currentTimeMillis(),
): CommandCenterSnapshot {
    val slices =
        targets.map { target ->
            val remote =
                try {
                    loader.loadServerSlice(
                        serverId = target.serverId,
                        serverLabel = target.serverLabel,
                        allowedProfiles = target.allowedProfiles,
                        activeSessionIdsByProfile = target.activeSessionIdsByProfile,
                        agentLabels = target.agentLabels,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    CommandCenterServerSlice(
                        serverId = target.serverId,
                        serverLabel = target.serverLabel,
                        allowedProfiles = target.allowedProfiles,
                        agentLabels = target.agentLabels,
                        serverError = err.message ?: "无法读取服务器状态",
                    )
                }
            remote.copy(
                runs = (target.localRuns + remote.runs).distinctBy { "${it.profile}:${it.sessionId}:${it.runId}" },
                approvals = (target.localApprovals + remote.approvals).distinctBy { "${it.profile}:${it.requestId}" },
                clarifications = (target.localClarifications + remote.clarifications).distinctBy { "${it.profile}:${it.requestId}" },
                scheduledResults = (remote.scheduledResults + target.localScheduledResults).distinctBy { "${it.profile}:${it.sessionId}" },
                deliveryErrors = (target.localDeliveryErrors + remote.deliveryErrors).distinctBy { "${it.profile}:${it.deliveryId}" },
            )
        }
    return CommandCenterAggregator.aggregate(
        slices = slices,
        nowEpochMs = nowEpochMs,
        markedReadIds = markedReadIds,
        markedUnreadIds = markedUnreadIds,
    )
}
