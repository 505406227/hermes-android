package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Request

internal enum class ModelPermission(
    val local: Boolean,
) {
    Pending(false),
    Cached(true),
    Current(true),
    Revoked(false),
}

/** Bind a visible catalog and its permission to one publication. A same-name
 * replacement cannot borrow a previous snapshot while its own read is pending. */
internal class AdmittedModelCatalog(
    private val snapshot: ModelCatalogSnapshot,
    private val sameOwner: () -> Boolean,
) {
    fun visible(issue: ControlIssue?): ModelCatalogSnapshot? = snapshot.takeIf { issue != ControlIssue.Denied && sameOwner() }
}

private const val ACCESS_CHANGED = "登录或访问权限已变化。请重新打开。"
private const val VERIFY_ACCESS = "尚未核对 Bot 权限。请联网后核对。"

/** Bound once to the instance, user and profile grant that opened the page. Never write
 * to a newly selected profile, even if its display name or server origin is identical. */
internal class ModelWorkspaceAccess(
    val services: ServiceAvailability,
    val profile: String,
    val hostLabel: String,
    private val current: () -> Boolean,
    private val onUnauthorized: () -> Unit,
    private val profiles: BotProfileStore? = null,
    private val grant: Long? = null,
    private val catalogAdmitted: () -> Boolean = { false },
    private val catalogDenied: () -> Boolean = { false },
) {
    private val owner = services.rest("/api/config", profile = profile)
    private var revoked by mutableStateOf(false)

    @Volatile private var disposed = false

    // A legacy directory entry or a visible avatar alone does not grant model access.
    // The receipt only covers this account's on-device choices. It never permits HTTP.
    @Volatile private var approvedCache =
        profiles != null &&
            grant != null &&
            profiles.hasModelPreferenceReceipt(profile, grant)

    private fun sameOwner() = !disposed && !revoked && current() && services.isCurrent(owner)

    val permission: ModelPermission
        get() {
            if (!sameOwner() || catalogDenied()) return ModelPermission.Revoked
            if (profiles == null) return ModelPermission.Current
            if (profiles.loginExpired || profiles.directoryDenied) return ModelPermission.Revoked
            if (grant == null) {
                return if (!profiles.directoryVerified && profiles.directory == null) {
                    ModelPermission.Pending
                } else {
                    ModelPermission.Revoked
                }
            }
            if (profiles.avatarGrant(profile) != grant) return ModelPermission.Revoked
            if (profiles.directoryVerified) {
                approvedCache = true
                return ModelPermission.Current
            }
            return if (approvedCache || catalogAdmitted()) ModelPermission.Cached else ModelPermission.Pending
        }

    fun retire() {
        disposed = true
    }

    fun verifyLocal() {
        when (permission) {
            ModelPermission.Current, ModelPermission.Cached -> Unit
            ModelPermission.Pending -> throw ApiException(VERIFY_ACCESS, retryable = true)
            ModelPermission.Revoked -> throw ApiException(ACCESS_CHANGED, 403)
        }
    }

    fun routeIssue(network: NetworkEnvironment): ServiceIssue? =
        if (services.instancePath == ServicePath.LOOPBACK) null else network.accessIssue

    fun verify() {
        verifyLocal()
        if (permission != ModelPermission.Current) throw ApiException(VERIFY_ACCESS, retryable = true)
        routeIssue(services.network)?.let { throw ServiceReadDeferred(it, null) }
    }

    /** The only explicit recovery reads the roster. It cannot dispatch a previous operation. */
    suspend fun recheck() {
        if (permission == ModelPermission.Revoked || profiles == null) throw ApiException(ACCESS_CHANGED, 403)
        routeIssue(services.network)?.let { throw ServiceReadDeferred(it, null) }
        try {
            profiles.refreshDirectory()
        } catch (failure: ApiException) {
            if (failure.httpCode == 401 && sameOwner()) onUnauthorized()
            throw failure
        }
    }

    fun beforeRequest(request: Request) {
        verify()
        val route = services.requestTarget(request)
        // A query, download, login and removal have separate cooldowns. A manual write
        // can be attempted once, never scheduled for a later network or credential.
        services.requireRead(route, manual = request.method != "GET")
    }

    suspend fun <T> observeResult(action: suspend () -> T): T {
        try {
            val result = action()
            currentCoroutineContext().ensureActive()
            // A completed receipt is still valid if the route vanished after the response.
            // Never apply it to a replacement profile or a different authorization.
            verifyLocal()
            return result
        } catch (failure: ApiException) {
            if (failure.httpCode in setOf(401, 403) &&
                sameOwner() &&
                (profiles == null || profiles.avatarGrant(profile) == grant || profiles.loginExpired)
            ) {
                revoked = true
                if (failure.httpCode == 401) onUnauthorized()
            }
            throw failure
        }
    }
}

internal suspend fun <T> ModelWorkspaceAccess?.withAccess(action: suspend () -> T): T =
    if (this == null) action() else observeResult(action)
