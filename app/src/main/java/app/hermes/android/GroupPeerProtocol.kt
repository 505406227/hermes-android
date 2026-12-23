package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/** Only the public identity of the pinned seat belongs in a room snapshot. */
internal data class GroupPeerPin(
    val installation: String,
    val digest: String,
    val peer: String = installation,
)

internal fun GroupPeerPin.matches(other: GroupPeerPin) = installation == other.installation && digest == other.digest

private val installationPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,255}")
private val peerDigest = Regex("[a-f0-9]{64}")

internal fun JSONObject.peerInstallation(key: String = "authority_gateway_id"): String? =
    (opt(key) as? String)?.takeIf(installationPattern::matches)

internal fun groupPeerPin(
    target: JSONObject,
    profile: String,
): GroupPeerPin? {
    if (!nativeProfileName.matches(profile) || target.opt("kind") != "peer" || target.opt("profile") != profile) return null
    return GroupPeerPin(
        target.peerInstallation("installation_id") ?: return null,
        groupText(target, "capability_digest").takeIf(peerDigest::matches) ?: return null,
        target.peerInstallation("peer_id") ?: return null,
    )
}

internal data class GroupPeerCatalog(
    val pin: GroupPeerPin,
    val endpoint: String,
    val approval: String,
    val tools: List<String>,
    val maxIterations: Long,
    val policyDigest: String,
)

internal data class GroupPeerAccount(
    val server: DashboardServer,
    val account: String,
    val revision: Int,
) {
    override fun toString() = "GroupPeerAccount(redacted)"
}

internal data class GroupPeerChoice(
    val account: GroupPeerAccount,
    val profile: String,
    val catalog: GroupPeerCatalog,
) {
    val pin: GroupPeerPin get() = catalog.pin
    val label: String get() = "$profile · ${account.server.display.removePrefix("https://")}"

    override fun toString() = "GroupPeerChoice(redacted)"
}

internal class GroupPeerProblem(
    val notice: String,
) : Exception(notice)

private fun requirePeer(
    value: Boolean,
    reason: String = "对端身份或授权范围已变。请重新核对。",
) {
    if (!value) throw GroupPeerProblem(reason)
}

internal fun groupPeerCatalog(
    info: JSONObject,
    profile: String,
): GroupPeerCatalog? {
    if (!nativeProfileName.matches(profile) ||
        info.length() != 9 ||
        info.opt("persistent_process") != true ||
        info.opt("text") != true ||
        info.opt("attachments") != false
    ) {
        return null
    }
    val versions = info.optJSONArray("protocol_versions") ?: return null
    val links = info.optJSONArray("link_modes") ?: return null
    if ((0 until versions.length()).none { versions.opt(it) == 2 } ||
        (0 until links.length()).none { links.opt(it) == "direct" }
    ) {
        return null
    }
    val endpoint = info.optJSONObject("endpoint") ?: return null
    if (endpoint.length() != 3 || endpoint.opt("available") != true || endpoint.opt("transport_security") != "tls") return null
    val address = groupText(endpoint, "url").takeIf(::isSafePeerHttpsTargetUrl) ?: return null
    val policy = info.optJSONObject("execution_policy") ?: return null
    if (policy.length() != 6 || policy.nativeInteger("version") != 1L || policy.opt("target_profile") != profile) return null
    val enabled = policy.optJSONArray("enabled_toolsets") ?: return null
    if (enabled.length() !in 1..128) return null
    val tools = List(enabled.length()) { (enabled.opt(it) as? String)?.takeIf(installationPattern::matches) ?: return null }
    if ("bot_room" !in tools || tools.distinct().size != tools.size) return null
    return GroupPeerCatalog(
        pin =
            GroupPeerPin(
                info.peerInstallation("installation_id") ?: return null,
                groupText(info, "catalog_digest").takeIf(peerDigest::matches) ?: return null,
            ),
        endpoint = address,
        approval = groupText(policy, "approval_mode").takeIf { it == "manual" || it == "smart" } ?: return null,
        tools = tools,
        maxIterations = policy.nativeInteger("max_iterations")?.takeIf { it in 1L..9007199254740991L } ?: return null,
        policyDigest = groupText(policy, "policy_digest").takeIf(peerDigest::matches) ?: return null,
    )
}

internal fun peerCapabilities(
    reply: JSONObject,
    profile: String,
): GroupPeerCatalog {
    val methods = reply.optJSONArray("methods")
    requirePeer(
        methods != null &&
            (0 until methods.length()).any { methods.opt(it) == "groups.peer.invite" } &&
            (0 until methods.length()).any { methods.opt(it) == "groups.peer.revoke" },
        "对端不支持授权和撤销。请更新对端服务。",
    )
    val link = reply.optJSONObject("room_link")
    if (link == null || link.opt("enabled") != true) {
        throw GroupPeerProblem(
            when (link?.opt("reason")) {
                "execution_policy_unsupported" -> "请先在对端开启操作审批。"
                "endpoint_required" -> "请先在对端配置群聊服务地址。"
                "durable_run_storage_required" -> "请先在对端启用任务存储。"
                else -> "对端未启用跨服务器群聊。请在对端检查配置。"
            },
        )
    }
    val catalog =
        link.optJSONObject("catalog")?.let { groupPeerCatalog(it, profile) }
            ?: throw GroupPeerProblem("请检查对端的 HTTPS 地址、操作审批及纯文本群聊支持。")
    requirePeer(link.opt("profile") == profile && reply.peerInstallation() == catalog.pin.installation)
    return catalog
}

internal fun groupPeerMembers(
    locals: List<HostedGroupMember>,
    choices: List<GroupPeerChoice>,
): List<HostedGroupMember> {
    require(choices.distinctBy { it.pin.installation to it.profile.lowercase() }.size == choices.size) { "同一个 Bot 只能添加一次" }
    val used = locals.flatMap { listOf(it.handle.lowercase(), it.id.lowercase()) }.toMutableSet()
    return choices.map { choice ->
        var index = 1
        var handle: String
        do {
            handle = "peer-${index++}-${choice.profile.take(90)}"
        } while (!used.add(handle.lowercase()))
        HostedGroupMember(
            profile = choice.profile,
            id = "peer-${UUID.randomUUID()}",
            handle = handle,
            label = "${choice.profile} · @$handle".take(200),
            targetKind = "peer",
            pin = choice.pin,
        )
    }
}

internal fun HostedGroupRoom.hasSameGroupSeats(expected: HostedGroupRoom) =
    id == expected.id &&
        profile == expected.profile &&
        created &&
        members.size == expected.members.size &&
        members == expected.members &&
        authorityGateway != null &&
        authorityGateway == expected.authorityGateway &&
        authorityEpoch != null &&
        (expected.authorityEpoch == null || expected.authorityEpoch == authorityEpoch)

internal data class PeerGrantScope(
    val hostProfile: String,
    val roomId: String,
    val home: String,
    val epoch: Long,
    val memberId: String,
    val profile: String,
    val pin: GroupPeerPin,
    val origin: String,
    val account: String,
    val credentialRevision: Int,
) {
    override fun toString() = "PeerGrantScope(redacted)"
}

private fun HostedGroupRoom.scopeFor(
    member: HostedGroupMember,
    choice: GroupPeerChoice,
): PeerGrantScope {
    requirePeer(
        created &&
            members.singleOrNull { it.id == member.id } == member &&
            member.isRemote &&
            member.pin?.matches(choice.pin) == true &&
            member.profile == choice.profile &&
            authorityGateway != null &&
            authorityGateway != choice.pin.installation &&
            authorityEpoch != null,
    )
    return PeerGrantScope(
        profile,
        id,
        checkNotNull(authorityGateway),
        checkNotNull(authorityEpoch),
        member.id,
        member.profile,
        choice.pin,
        choice.account.server.originKey,
        choice.account.account,
        choice.account.revision,
    )
}

internal const val GROUP_GRANT_TTL_SECONDS = 86_400

internal enum class PeerGrantAction { Authorize, Reconnect, Revoke }

internal data class PeerGrantDeadline(
    val until: Long,
    val reported: Boolean,
) {
    fun label(): String {
        val text =
            java.time.Instant
                .ofEpochMilli(until)
                .atZone(java.time.ZoneId.systemDefault())
                .format(
                    java.time.format.DateTimeFormatter
                        .ofPattern("M 月 d 日 HH:mm"),
                )
        return if (reported) "对端回执 · 至 $text" else "本机估算 · 约至 $text，实际以对端为准"
    }
}

internal data class PeerInviteStart(
    val wall: Long,
    val elapsed: Long,
)

/**
 * Only the original issuer can revoke a grant. Keep it in memory for the reviewed login and seat.
 * The v1.0.8 RPC omits the REST service's expiry fields. The fallback is a conservative local
 * display and discard time, never evidence of remote authorization or revocation.
 */
internal class PeerGrantVault(
    private val clock: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
    private val cleanup: CoroutineScope? = null,
) {
    private class Issued(
        val grant: String,
        val catalog: GroupPeerCatalog,
        val deadline: PeerGrantDeadline,
        val elapsedLimit: Long,
        var timer: Job? = null,
    )

    private val grants = LinkedHashMap<PeerGrantScope, Issued>()

    fun start() = PeerInviteStart(clock(), elapsed())

    @Synchronized
    fun remember(
        key: PeerGrantScope,
        grant: String,
        catalog: GroupPeerCatalog,
        started: PeerInviteStart,
        reply: JSONObject,
    ) {
        expire()
        requirePeer(key !in grants, "本次登录已有授权。请使用原授权连接或撤销。")
        val local = started.wall + GROUP_GRANT_TTL_SECONDS * 1000L
        val times =
            listOf("expires_at", "status_expires_at").mapNotNull { name ->
                if (!reply.has(name)) return@mapNotNull null
                val seconds = (reply.opt(name) as? Number)?.toDouble()
                if (seconds == null || !seconds.isFinite() || seconds <= 0.0) {
                    throw GroupPeerProblem("对端时限无法确认。未登记连接，请检查对端授权。")
                }
                (seconds * 1000.0).toLong()
            }
        val remote = times.minOrNull()
        val until = minOf(local, remote ?: local)
        val limit = started.elapsed + (until - started.wall)
        requirePeer(until > clock() && limit > elapsed(), "授权时限已过。请核对设备时间和对端状态。")
        val issued = Issued(grant, catalog, PeerGrantDeadline(until, remote != null && remote <= local), limit)
        grants[key] = issued
        issued.timer =
            cleanup?.launch {
                // Deliberately capture no grant bytes in a suspended continuation.
                delay(minOf(until - clock(), limit - elapsed()).coerceAtLeast(1))
                expire()
            }
    }

    @Synchronized
    fun expiry(key: PeerGrantScope): PeerGrantDeadline? {
        expire()
        return grants[key]?.deadline
    }

    @Synchronized
    private fun drop(keys: Collection<PeerGrantScope>) {
        keys.forEach { grants.remove(it)?.timer?.cancel() }
    }

    @Synchronized
    private fun expire() {
        val wall = clock()
        val ticks = elapsed()
        drop(grants.filterValues { it.deadline.until <= wall || it.elapsedLimit <= ticks }.keys)
    }

    @Synchronized
    private fun original(key: PeerGrantScope): Issued {
        expire()
        return grants[key] ?: throw GroupPeerProblem("本次登录没有可用的原授权。请在授权设备上查看。")
    }

    suspend fun revoke(
        key: PeerGrantScope,
        call: GroupRpc,
        guard: () -> Unit,
    ) {
        currentCoroutineContext().ensureActive()
        guard()
        val issued = original(key)
        val reply = call("groups.peer.revoke", JSONObject().put("grant", issued.grant))
        guard()
        requirePeer(reply.opt("revoked") == true && reply.acceptsPeerOperation(), "未收到对端撤销回执。请核对后再操作。")
        synchronized(this) {
            if (grants[key] === issued) drop(listOf(key))
        }
    }

    suspend fun register(
        key: PeerGrantScope,
        catalog: JSONObject,
        call: GroupRpc,
        guard: () -> Unit,
    ) {
        currentCoroutineContext().ensureActive()
        guard()
        val issued = original(key)
        requirePeer(groupPeerCatalog(catalog, key.profile) == issued.catalog)
        val receipt =
            call(
                "groups.peer.register",
                JSONObject()
                    .put("room_id", key.roomId)
                    .put("member_id", key.memberId)
                    .put("target_profile", key.profile)
                    .put("target_url", issued.catalog.endpoint)
                    .put("catalog", catalog)
                    .put("grant", issued.grant),
            )
        guard()
        requirePeer(
            receipt.acceptsPeerOperation() &&
                receipt.opt("registered") == true &&
                receipt.opt("mode") == "direct" &&
                receipt.opt("transport_security") == "tls" &&
                receipt.opt("target_install_id") == key.pin.installation &&
                receipt.opt("target_profile") == key.profile,
            "群主未确认连接。请查看成员状态。",
        )
        requirePeer(original(key) === issued, "原授权已变化，请刷新成员状态。")
    }

    @Synchronized
    fun forget(
        profile: String,
        room: String? = null,
    ) {
        drop(grants.keys.filter { it.hostProfile == profile && (room == null || it.roomId == room) })
    }

    @Synchronized
    fun retainLogin(revision: Int) {
        drop(grants.keys.filter { it.credentialRevision != revision })
    }

    @Synchronized
    fun clear() = drop(grants.keys.toList())
}

private fun JSONObject.acceptsPeerOperation() =
    (!has("success") || opt("success") == true) && (!has("ok") || opt("ok") == true) && isNull("error")

internal fun PeerGrantVault.expiresFor(
    room: HostedGroupRoom,
    member: HostedGroupMember,
    choice: GroupPeerChoice,
): PeerGrantDeadline? = expiry(room.scopeFor(member, choice))

internal suspend fun updateGroupPeer(
    room: HostedGroupRoom,
    member: HostedGroupMember,
    choice: GroupPeerChoice,
    hostCall: GroupRpc,
    peerCall: GroupRpc,
    vault: PeerGrantVault,
    action: PeerGrantAction,
    guard: () -> Unit,
) {
    val scope = room.scopeFor(member, choice)

    suspend fun verifyRoom(): JSONObject {
        currentCoroutineContext().ensureActive()
        guard()
        val state = hostCall("groups.state", JSONObject().put("room_id", room.id))
        guard()
        requirePeer(
            state.acceptsPeerOperation() && readGroupStateRoom(room.profile, state).hasSameGroupSeats(room),
            "群主或成员已变化。请刷新群聊。",
        )
        return state
    }
    verifyRoom()
    val caps = peerCall("groups.capabilities", JSONObject())
    guard()
    requirePeer(caps.acceptsPeerOperation() && choicesMatch(caps, choice))
    val catalog =
        when (action) {
            PeerGrantAction.Revoke -> {
                vault.revoke(scope, peerCall, guard)
                return
            }
            PeerGrantAction.Reconnect -> caps.getJSONObject("room_link").getJSONObject("catalog")
            PeerGrantAction.Authorize -> {
                requirePeer(vault.expiry(scope) == null, "本次登录已有授权，请使用原授权连接。")
                currentCoroutineContext().ensureActive()
                guard()
                val started = vault.start()
                val invitation =
                    peerCall(
                        "groups.peer.invite",
                        JSONObject()
                            .put("room_id", room.id)
                            .put("member_id", scope.memberId)
                            .put("home_install_id", scope.home)
                            .put("authority_gateway_id", scope.home)
                            .put("authority_epoch", scope.epoch)
                            .put("ttl_seconds", GROUP_GRANT_TTL_SECONDS),
                    )
                guard()
                val offered = invitation.optJSONObject("catalog") ?: throw GroupPeerProblem("对端未返回授权范围。请核对连接。")
                val endpoint = invitation.optJSONObject("endpoint")
                requirePeer(
                    invitation.acceptsPeerOperation() &&
                        invitation.opt("target_profile") == scope.profile &&
                        groupPeerCatalog(offered, scope.profile) == choice.catalog &&
                        endpoint != null &&
                        endpoint.opt("url") == choice.catalog.endpoint &&
                        endpoint.opt("available") == true &&
                        endpoint.opt("transport_security") == "tls",
                )
                val grant =
                    groupText(invitation, "grant").takeIf { it.isNotBlank() && it.length <= 4096 }
                        ?: throw GroupPeerProblem("未收到对端授权。请检查对端。")
                vault.remember(scope, grant, choice.catalog, started, invitation)
                offered
            }
        }
    vault.register(scope, catalog, hostCall, guard)
    val live = verifyRoom()
    val routes = readGroupPeerRoutes(live.optJSONObject("driver_status"))
    requirePeer(routes.singleOrNull { it.first == member.id }?.second == "ready", "已登记。连接状态待确认，请刷新群聊。")
    requirePeer(vault.expiry(scope) != null, "授权时限已过。请先检查对端状态。")
}

internal fun choicesMatch(
    reply: JSONObject,
    choice: GroupPeerChoice,
): Boolean = peerCapabilities(reply, choice.profile) == choice.catalog
