package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class GuideRouteUnavailable : Exception()

internal fun NativeGatewayRpcException.missingGuideMethod(): Boolean =
    code == -32601 || reason == "method_not_found" || reason == "unknown_method"

internal enum class GuideImageRoute { None, Direct, Session }

internal fun guideImageRoute(direct: Boolean, directVision: Boolean?, description: JSONObject?): GuideImageRoute =
    when {
        direct && directVision != false -> GuideImageRoute.Direct
        direct -> GuideImageRoute.None
        description?.supportsGuideImageSession() == true -> GuideImageRoute.Session
        else -> GuideImageRoute.None
    }

internal enum class GuideRouteStatus {
    Checking, Ready, Reselect, Unsupported, Offline,
}

internal fun guideRouteAvailable(model: FirstTurnModel?, local: Boolean, direct: Boolean): Boolean =
    model == null || direct || (model.effort == null && !(local && model.provider.startsWith("custom:")))

private class GuideCatalogReadFailure(val error: ApiException) : Exception(error)

/** Failure to fetch the catalog is not a rejection of a previously verified selection. */
internal suspend fun FirstTurnModel.checkGuideSelection(
    profile: String,
    contract: NativeChatContract,
    read: suspend (String, JSONObject) -> JSONObject,
) {
    try {
        checkForCreate(profile, contract) { method, params ->
            try {
                read(method, params)
            } catch (failure: ApiException) {
                throw GuideCatalogReadFailure(failure)
            }
        }
    } catch (failure: GuideCatalogReadFailure) {
        throw failure.error
    }
}

internal fun defaultGuideModel(
    profile: String,
    caps: FirstTurnCapabilities,
    catalog: ModelCatalogSnapshot,
): FirstTurnModel? {
    val params = firstTurnParameters(profile, caps, catalog, null)
    val current = FirstTurnModel(profile, catalog.currentProvider, catalog.currentModel, params.reasoningEffort)
    return current.takeIf { it.allowed(profile, caps, catalog) }
}

/** Use exactly the configured provider, never search the other saved keys for a similar model. */
private suspend fun GuideSource.localDefault(connection: NativeGatewayConnection, description: JSONObject): FirstTurnModel? {
    val phone = account.api.phone ?: return null
    if (profile != "default") return null
    val client = account.api.sessionControl(account.storage.key, GatewayCapabilityCache(), SessionWriteCoordinator())
    val caps = description.firstTurnCapabilities()
    if (!caps.model) return null
    val catalog = client.fetchModelCatalog(profile, connection)
    if (!phone.supportsGuide(profile, catalog.currentProvider)) return null
    val effort = if (caps.reasoning && catalog.effortsFor(catalog.currentProvider, catalog.currentModel).isNotEmpty()) {
        val result = kotlinx.coroutines.withTimeoutOrNull(3500L) {
            client.readReasoningEffort(connection, profile, null, account.api.nativeGateway.withProfile(profile).currentConnectionGeneration)
        }
        (result as? CachedProbeResult.Available)?.value
    } else null
    return defaultGuideModel(profile, caps, catalog.copy(defaultReasoningEffort = effort))
}

/** Verify only the account, Bot, selected model and gateway. No chat, model call, or page is opened here. */
internal suspend fun GuideSource.checkGuideRoute(): GuideRouteStatus = withContext(Dispatchers.IO) {
    val gateway = account.api.nativeGateway
    try {
        if (!authorized()) return@withContext GuideRouteStatus.Reselect
        val directory = gateway.knownDirectory ?: gateway.profileDirectory()
        if (profile !in directory.profiles || !authorized()) return@withContext GuideRouteStatus.Reselect
        val connection = gateway.withProfile(profile).open(expectedAuthentication = authentication, receivePrompts = false)
        try {
            if (connection.contract != NativeChatContract.SessionAuthority) return@withContext GuideRouteStatus.Unsupported
            val phone = account.api.phone
            // Reuse the catalog probe. A server without the image extension can still answer text.
            val description = try {
                connection.call("runtime.describe", JSONObject())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: NativeGatewayRpcException) {
                if (model != null || !error.missingGuideMethod()) throw error
                JSONObject()
            } catch (error: ApiException) {
                if (model != null || error.httpCode in setOf(401, 403)) throw error
                JSONObject()
            }
            var direct = false
            if (model != null) {
                model.checkGuideSelection(profile, connection.contract) { method, params ->
                    if (method == "runtime.describe") description else connection.call(method, params).also {
                        if (method == "model.options") phone?.captureGuideOptions(profile, it)
                    }
                }
                direct = phone?.supportsGuide(profile, model.provider) == true
                if (!guideRouteAvailable(model, phone != null, direct)) return@withContext GuideRouteStatus.Reselect
            } else if (phone != null) {
                val current = localDefault(connection, description)
                direct = current != null
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!authorized()) return@withContext GuideRouteStatus.Reselect
                follow(current)
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!authorized()) return@withContext GuideRouteStatus.Reselect
            val vision = activeModel?.let { phone?.guideVision(profile, it.provider, it.model) }
            imageRoute = guideImageRoute(direct, vision, description)
            GuideRouteStatus.Ready
        } finally {
            connection.close()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: FirstTurnMismatch) {
        GuideRouteStatus.Reselect
    } catch (failure: NativeGatewayRpcException) {
        when {
            failure.reason in setOf("profile_mismatch", "profile_not_found", "profile_unavailable", "permission_denied") ->
                GuideRouteStatus.Reselect
            failure.code == -32601 -> GuideRouteStatus.Unsupported
            else -> GuideRouteStatus.Offline
        }
    } catch (_: Exception) {
        GuideRouteStatus.Offline
    }
}
