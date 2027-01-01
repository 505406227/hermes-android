package app.hermes.android

import android.content.res.Resources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal fun groupPeerNotice(
    error: Exception,
    service: String = "对端",
    resources: Resources? = null,
): String =
    when {
        error is GroupPeerProblem -> error.notice
        error is ServiceReadDeferred ->
            "$service · ${resources?.let { connectionProblem(it, error.issue) } ?: error.issue.name}"
        error is ApiException && error.httpCode == 401 -> "请重新登录${service}服务器，再核对成员。"
        error is ApiException &&
            error.httpCode == 403 ||
            error is NativeGatewayRpcException &&
            error.reason == "permission_denied" -> "无权操作。请检查${service}账号与 Bot 权限。"
        error is ApiException && error.httpCode == 429 -> "${service}请求过多。请稍后刷新。"
        error is ApiException && error.httpCode >= 500 -> "${service}服务异常。请稍后刷新。"
        error is NativeGatewayRpcException && error.reason == "peer_unreachable" ->
            "群主无法连接对端。请检查两台服务器之间的网络。"
        error is NativeGatewayRpcException && error.reason == "peer_target_mismatch" ->
            "对端身份或授权范围已变化。请重新核对。"
        error is NativeGatewayRpcException && error.reason == "invalid_room_grant" ->
            "对端未接受原授权。请检查授权是否到期或已撤销。"
        error is javax.net.ssl.SSLException -> "无法验证${service}服务器。请检查地址和证书。"
        error is UnknownHostException -> "找不到${service}服务器。请检查网络和地址。"
        error is SocketTimeoutException -> "${service}连接超时。请先刷新成员状态。"
        else -> "未能核对${service}状态。请检查连接和登录账号。"
    }

internal data class GroupPeerDirectory(
    val owner: GroupPeerAccount,
    val names: List<String>,
)

/** Local reads are opt-in. A peer's login fault never signs the owner out. */
internal class GroupPeerCoordinator(
    private val dashboard: DashboardSessions,
    private val primary: Api,
    private val groups: HostedGroups,
    private val profiles: BotProfileStore,
    private val current: DeliveryPermission,
    private val resources: (() -> Resources)? = null,
) {
    private val account = dashboard.account
    private val revision = dashboard.credentialRevision
    private val homeAuth = primary.nativeGateway.authenticationGeneration

    init {
        groups.retainPeerLogin(revision)
    }

    val valid: Boolean get() =
        account != null &&
            dashboard.account === account &&
            account.api === primary &&
            dashboard.credentialRevision == revision &&
            primary.nativeGateway.authenticationGeneration == homeAuth &&
            dashboard.switching == null &&
            primary.origin.isHttps &&
            current()

    val servers: List<DashboardServer> get() =
        if (!valid) emptyList() else dashboard.servers.filter { it.origin.isHttps && it.origin != primary.origin }

    val home: String get() = primary.origin.toString().trimEnd('/')

    private fun checkAccess(allowed: Boolean) {
        if (!allowed) throw GroupPeerProblem("登录或成员权限已变化。请重新核对。")
    }

    private suspend fun <T> withPeer(
        server: DashboardServer,
        expected: GroupPeerAccount? = null,
        profile: String? = null,
        block: suspend (Api, GroupPeerAccount, List<String>, DeliveryPermission) -> T,
    ): T {
        checkAccess(server in servers)
        currentCoroutineContext().ensureActive()
        return dashboard.withSavedPeerApi(server.originKey) { api ->
            val owner = GroupPeerAccount(server, api.taskAccountKey() ?: throw GroupPeerProblem("请先登录对端服务器。"), revision)
            val auth = api.nativeGateway.authenticationGeneration
            val active = {
                server in servers &&
                    api.origin == server.origin &&
                    api.taskAccountKey() == owner.account &&
                    auth == api.nativeGateway.authenticationGeneration
            }
            checkAccess(active() && (expected == null || expected == owner))
            val names = api.nativeGateway.profileDirectory().profiles
            checkAccess(active() && (profile == null || profile in names))
            val access = profile?.let { api.nativeGateway.phoneProfileAccess(it) }
            val retained = { active() && access?.current != false }
            checkAccess(retained())
            val result = block(api, owner, names, retained)
            currentCoroutineContext().ensureActive()
            checkAccess(retained())
            result
        }
    }

    suspend fun directory(server: DashboardServer): GroupPeerDirectory =
        withPeer(server) { _, owner, names, _ -> GroupPeerDirectory(owner, names) }

    suspend fun inspect(
        owner: GroupPeerAccount,
        profile: String,
    ): GroupPeerChoice =
        withPeer(owner.server, owner, profile) { api, _, _, retained ->
            api.nativeGateway.withProfile(profile).withGroupConnection(beforeSend = { checkAccess(retained()) }) { call ->
                val caps = call("groups.capabilities", org.json.JSONObject())
                GroupPeerChoice(owner, profile, peerCapabilities(caps, profile))
            }
        }

    suspend fun create(
        draft: HostedGroupRoom,
        choices: List<GroupPeerChoice>,
        verifyOnly: Boolean,
        onSubmitting: () -> Unit,
        onCreated: (HostedGroupRoom) -> Unit,
        onResult: (GroupPeerChoice, String) -> Unit,
    ) {
        val grants = draft.members.filter { it.isLocal }.associate { it.profile to profiles.profileGrant(it.profile) }

        fun permitted() = valid && profiles.directoryVerified && grants.all { (id, grant) -> profiles.avatarGrant(id) == grant }
        checkAccess(permitted())
        val pairs =
            draft.members.filter { it.isRemote }.map { member ->
                val target =
                    choices.singleOrNull { member.pin == it.pin && member.profile == it.profile }
                        ?: throw GroupPeerProblem("请重新选择每个对端成员。")
                member to target
            }
        if (!verifyOnly) {
            for ((_, target) in pairs) {
                checkAccess(permitted())
                if (inspect(target.account, target.profile) != target) {
                    throw GroupPeerProblem("${target.label} 的授权范围已变化。请重新选择。")
                }
            }
        }
        checkAccess(permitted())
        if (!verifyOnly) onSubmitting()
        val room = groups.establishPeerRoom(draft, verifyOnly, ::permitted)
        checkAccess(permitted())
        onCreated(room)
        if (verifyOnly) return
        for ((member, choice) in pairs) {
            currentCoroutineContext().ensureActive()
            checkAccess(permitted())
            val result =
                try {
                    change(room, member, choice, PeerGrantAction.Authorize)
                    "已连接"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    "未确认连接。${groupPeerNotice(error, resources = resources?.invoke())}"
                }
            checkAccess(permitted())
            onResult(choice, result)
        }
    }

    fun expires(
        room: HostedGroupRoom,
        member: HostedGroupMember,
        choice: GroupPeerChoice,
    ): PeerGrantDeadline? = if (valid && choice.account.revision == revision) groups.peerExpiry(room, member, choice) else null

    suspend fun change(
        room: HostedGroupRoom,
        member: HostedGroupMember,
        choice: GroupPeerChoice,
        action: PeerGrantAction,
    ) {
        val actor = profiles.profileGrant(room.profile)
        val permission = groups.captureDownload(room)

        fun allowed() = valid && profiles.directoryVerified && profiles.avatarGrant(room.profile) == actor && permission()
        checkAccess(allowed())
        withPeer(choice.account.server, choice.account, member.profile) { api, _, _, retained ->
            groups.changePeer(room, member, choice, api.nativeGateway, action) { retained() && allowed() }
        }
        checkAccess(allowed())
    }
}
