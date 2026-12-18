package app.hermes.android

import kotlinx.coroutines.CancellationException

internal enum class GuideRouteStatus { Checking, Ready, Reselect, Offline, Unsupported }

/** A grant follows the signed-in account and the chosen Bot, never an independently configured model. */
internal class GuideSource(val account: DashboardAccount, val profile: String, val displayName: String = profile) {
    val authentication = account.api.nativeGateway.authenticationGeneration

    fun authorized(): Boolean {
        val gateway = account.api.nativeGateway
        return account.api.hasSession() && authentication == gateway.authenticationGeneration &&
            nativeProfileName.matches(profile) && gateway.knownDirectory?.profiles?.contains(profile) != false
    }

    suspend fun checkGuideRoute(): GuideRouteStatus {
        if (!authorized()) return GuideRouteStatus.Reselect
        return try {
            val gateway = account.api.nativeGateway
            if (profile !in gateway.profileDirectory().profiles || !authorized()) GuideRouteStatus.Reselect
            else if (!gateway.updatePhoneAccess(profile)) GuideRouteStatus.Unsupported
            else if (authorized()) GuideRouteStatus.Ready else GuideRouteStatus.Reselect
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            GuideRouteStatus.Offline
        }
    }
}
