package app.hermes.android

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

internal enum class ResultNoticeAccess { Current, Cached, Denied, Retry }

internal class ReviewedNotice(
    val access: ResultNoticeAccess,
    val result: TaskResult? = null,
)

/** One selection per signed-in workspace. Only a successfully consumed link replaces its predecessor. */
internal class NoticeOpenings(
    private val dismiss: () -> Unit,
) {
    private var latest by mutableStateOf(Any())
    private var permission: DeliveryPermission = { true }

    fun begin(grant: DeliveryPermission = { true }): DeliveryPermission {
        val token = Any()
        latest = token
        permission = grant
        dismiss()
        return { latest === token && grant() }
    }

    /** Invalidates any pending delayed opening without replacing it with a new grant. */
    fun supersede() {
        latest = Any()
        permission = { true }
        dismiss()
    }

    fun permitted() = permission()
}

internal fun ResultSource.confirmStandardMode(
    verified: Boolean,
    refreshFailed: Boolean,
    cachedGrant: Boolean,
): Boolean =
    when (kind) {
        ResultKind.Group -> verified || refreshFailed && cachedGrant
        ResultKind.Schedule -> verified
        else -> false
    }

internal fun TaskResult.noticeReview(
    access: ResultNoticeAccess,
    roomCached: Boolean,
): ReviewedNotice =
    when {
        access == ResultNoticeAccess.Denied || access == ResultNoticeAccess.Retry -> ReviewedNotice(access)
        access == ResultNoticeAccess.Cached && source.kind == ResultKind.Group && (body.isBlank() || !roomCached) ->
            ReviewedNotice(ResultNoticeAccess.Retry)
        else -> ReviewedNotice(access, this)
    }

/** A partial directory can remove a previously confirmed Bot even when refresh later fails. */
internal fun DashboardAccount.permitsNotice(
    context: Context,
    profile: String?,
): Boolean {
    val bot = profile?.takeIf(nativeProfileName::matches) ?: return false
    return signedInForReminders() &&
        api.nativeGateway.phoneProfileAccess(bot).current &&
        MobileReminderRoster(context, storage.identity).permits(mobileReminderOwner(this, bot)) == true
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

/** Only a group tap may need a directory lookup before its receipt is visible.
 * The result list and private conversation visibility rules remain unchanged. */
internal fun ResultNoticeTap.target(
    visible: List<TaskResult>,
    receipts: List<TaskResult>,
): TaskResult? {
    if (!current) return null
    return visible.singleOrNull { it.key == key }
        ?: receipts.singleOrNull { it.key == key && it.source.kind == ResultKind.Group }
}

internal suspend fun reviewResultNotice(
    account: DashboardAccount,
    item: TaskResult,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    groups: HostedGroups,
    onDenied: (String) -> Unit,
    valid: () -> Boolean,
): ReviewedNotice {
    val denied = ReviewedNotice(ResultNoticeAccess.Denied)
    val source = item.source
    val profile = source.profile ?: return denied
    val grant = profiles.avatarGrant(profile) ?: return denied
    val gateway = account.api.nativeGateway
    val auth = gateway.authenticationGeneration
    val route = gateway.phoneProfileAccess(profile)
    val permissions =
        when (source.kind) {
            ResultKind.Native -> listOf(source.owner, source.storedId).distinct().map { sprint.captureDeliveryAccess(profile, it) }
            // The caller captured the room grant at click time, before the directory or mode dialog could suspend.
            ResultKind.Group -> emptyList()
            else -> return denied
        }

    fun current() =
        route.current &&
            gateway.authenticationGeneration == auth &&
            profiles.avatarGrant(profile) == grant &&
            permissions.all { it() } &&
            account.signedInForReminders() &&
            valid()

    var preview = item
    var invalidRoom = false
    val access =
        reviewResultPermission({ !invalidRoom && current() }) {
            if (profile !in gateway.profileDirectory().profiles || !current()) return@reviewResultPermission false
            if (source.kind == ResultKind.Group) {
                // A timeout checking visibility after invalid_params must not turn the refused tap into an offline preview.
                preview = groups.verifyNoticeRoom(item, ::current) { invalidRoom = true } ?: return@reviewResultPermission false
                true
            } else {
                account.api.verifyNoticeSession(source, ::current, onDenied)
            }
        }
    return preview.noticeReview(access, source.kind == ResultKind.Group && groups.noticeRoom(source) != null)
}
