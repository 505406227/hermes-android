package app.hermes.android

import kotlinx.coroutines.CancellationException

internal const val SERVER_UPGRADE_REQUIRED_MESSAGE =
    "服务器版本低于 v1.1.1，请先在服务端执行 hermes update 升级到 v1.1.1 及以上"

internal enum class GuideRouteStatus { Checking, Ready, Reselect, Offline, Unsupported, UpgradeRequired, Denied, Ambiguous }

internal fun PhoneProtocol.route(): GuideRouteStatus =
    when {
        !supported -> GuideRouteStatus.Unsupported
        !profiles || !connections || !allowlist -> GuideRouteStatus.UpgradeRequired
        else -> GuideRouteStatus.Ready
    }

internal fun phoneRouteFailure(error: Exception): GuideRouteStatus =
    when (error) {
        is CancellationException -> throw error
        is NativeGatewayRpcException ->
            when {
                error.reason in setOf("profile_mismatch", "profile_not_found") -> GuideRouteStatus.Reselect
                error.code in setOf(4001, 4003, 4401, 4403) ||
                    error.reason in setOf("unauthorized", "forbidden", "permission_denied") -> GuideRouteStatus.Denied
                GatewayCapabilityCache.classifyWsError("client.capabilities", error) == CapabilityErrorDisposition.Unsupported ->
                    GuideRouteStatus.Unsupported
                else -> GuideRouteStatus.Offline
            }
        is ApiException -> if (error.httpCode in setOf(401, 403)) GuideRouteStatus.Denied else GuideRouteStatus.Offline
        is SecurityException -> GuideRouteStatus.Denied
        else -> GuideRouteStatus.Offline
    }

/** A grant follows the signed-in account and the chosen Bot, never an independently configured model. */
internal class GuideSource(
    val account: DashboardAccount,
    val profile: String,
    val displayName: String = profile,
) {
    val authentication = account.api.nativeGateway.authenticationGeneration
    val access = account.api.nativeGateway.phoneProfileAccess(profile)

    fun authorized(): Boolean {
        val gateway = account.api.nativeGateway
        return access.current &&
            account.api.hasSession() &&
            authentication == gateway.authenticationGeneration &&
            nativeProfileName.matches(profile) &&
            gateway.knownDirectory?.profiles?.contains(profile) != false
    }

    suspend fun checkGuideRoute(): GuideRouteStatus {
        if (!authorized()) return GuideRouteStatus.Reselect
        return try {
            val gateway = account.api.nativeGateway
            if (profile !in gateway.profileDirectory().profiles || !authorized()) {
                GuideRouteStatus.Reselect
            } else {
                gateway.updatePhoneAccess(profile).takeIf { authorized() } ?: GuideRouteStatus.Reselect
            }
        } catch (error: Exception) {
            phoneRouteFailure(error)
        }
    }
}
