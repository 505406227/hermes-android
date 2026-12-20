package app.hermes.android

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException

internal enum class ResultNoticeAccess { Current, Cached, Denied }

/** A partial directory can remove a previously confirmed Bot even when refresh later fails. */
internal fun DashboardAccount.permitsNotice(
    context: Context,
    profile: String?,
): Boolean {
    val bot = profile?.takeIf(nativeProfileName::matches) ?: return false
    return signedInForReminders() &&
        api.nativeGateway.phoneProfileAccess(bot).current &&
        MobileReminderRoster(context, storage.identity).permits(mobileReminderOwner(this, bot)) != false
}

/** A transient outage can preserve an existing local grant. It can never create one. */
internal suspend fun reviewResultPermission(
    current: () -> Boolean,
    refresh: suspend () -> Boolean,
): ResultNoticeAccess {
    if (!current()) return ResultNoticeAccess.Denied
    val verified =
        try {
            withTimeoutOrNull(5_000L) { refresh() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: ApiException) {
            if (failure.retryable && (failure.httpCode in setOf(0, 408, 429) || failure.httpCode in 500..599)) null else false
        } catch (_: IOException) {
            null
        } catch (_: Exception) {
            false
        }
    return when {
        !current() || verified == false -> ResultNoticeAccess.Denied
        verified == null -> ResultNoticeAccess.Cached
        else -> ResultNoticeAccess.Current
    }
}

/** Metadata is sufficient. Do not fetch a transcript or follow an alternative session. */
internal suspend fun Api.verifyNoticeSession(
    source: ResultSource,
    current: () -> Boolean,
    onDenied: (String) -> Unit,
): Boolean {
    val profile = source.profile ?: return false
    if (source.kind != ResultKind.Native || !current()) return false
    val result = getSession(source.storedId, profile)
    if (!current()) return false
    val failure = result.exceptionOrNull() as? ApiException
    if (failure?.httpCode == 403 || result.isSuccess && result.getOrNull() == null) {
        onDenied(profileSessionKey(profile, source.storedId))
        return false
    }
    // Invalid JSON and a response for a different session are retryable too.
    if (failure?.httpCode == 0 && failure !is DashboardTransportFailure) return false
    return result.getOrThrow() != null
}

internal suspend fun reviewResultNotice(
    account: DashboardAccount,
    source: ResultSource,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    groups: HostedGroups,
    onDenied: (String) -> Unit,
    valid: () -> Boolean,
): ResultNoticeAccess {
    val profile = source.profile ?: return ResultNoticeAccess.Denied
    val grant = profiles.avatarGrant(profile) ?: return ResultNoticeAccess.Denied
    val gateway = account.api.nativeGateway
    val auth = gateway.authenticationGeneration
    val route = gateway.phoneProfileAccess(profile)
    val room =
        if (source.kind == ResultKind.Group) {
            groups.rooms.singleOrNull {
                it.key == source.owner && it.profile == profile && it.created && it.members.isNotEmpty()
            } ?: return ResultNoticeAccess.Denied
        } else {
            null
        }
    val permissions =
        when (source.kind) {
            ResultKind.Native -> listOf(source.owner, source.storedId).distinct().map { sprint.captureDeliveryAccess(profile, it) }
            ResultKind.Group -> listOf(groups.captureDownload(requireNotNull(room)))
            else -> return ResultNoticeAccess.Denied
        }

    fun current() =
        route.current &&
            gateway.authenticationGeneration == auth &&
            profiles.avatarGrant(profile) == grant &&
            permissions.all { it() } &&
            account.signedInForReminders() &&
            valid()
    return reviewResultPermission(::current) {
        if (profile !in gateway.profileDirectory().profiles || !current()) return@reviewResultPermission false
        if (room != null) return@reviewResultPermission groups.verifyNoticeRoom(room, ::current)
        account.api.verifyNoticeSession(source, ::current, onDenied)
    }
}

/** Check only the original room, without joining it or reading any log entries. */
internal suspend fun checkNoticeRoom(
    room: HostedGroupRoom,
    current: () -> Boolean,
    onDenied: (HostedGroupRoom) -> Unit,
    call: GroupRpc,
): Boolean {
    if (!room.created || room.members.isEmpty() || !current()) return false
    val state =
        try {
            call("groups.state", JSONObject().put("room_id", room.id))
        } catch (failure: Exception) {
            if (!failure.groupAccessLost(roomQuery = true)) throw failure
            if (current()) onDenied(room)
            return false
        }
    if (!current()) return false
    val row = state.optJSONObject("room") ?: return false
    if (row.nativeText("room_id") != room.id ||
        listOf(state, row).any { it.has("profile") && it.nativeText("profile") != room.profile }
    ) {
        return false
    }
    val fresh = readGroupStateRoom(room.profile, state)
    if (fresh.key != room.key || fresh.updatedAt < room.updatedAt || !current()) return false
    if (!row.isNull("disbanded_at")) {
        val ended = (row.opt("disbanded_at") as? Number)?.toDouble()
        if (ended != null && ended.isFinite() && ended > 0) onDenied(room)
        return false
    }
    return fresh.created && fresh.members.isNotEmpty()
}
