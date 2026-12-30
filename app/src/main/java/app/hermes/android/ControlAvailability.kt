package app.hermes.android

import org.json.JSONObject
import java.io.IOException

/** Older services omit both fields. A conflicting echo must never confirm a pending choice. */
internal fun JSONObject.checkControlOwner(
    profile: String,
    sid: String?,
) {
    if (has("profile") &&
        opt("profile") != profile ||
        has("session_id") &&
        !(sid == null && isNull("session_id")) &&
        opt("session_id") != sid
    ) {
        throw ApiException("这次读取的会话信息不匹配")
    }
}

/** Explain an unavailable public control without exposing a protected Bot, session or model. */
internal enum class ControlIssue(
    val label: String,
    val reason: String,
    val canCheck: Boolean = false,
) {
    Checking("加载中", "正在加载可用功能"),
    Offline("离线", "连接中断，联网后再重试", true),
    Restricted("联网受限", "请检查系统对此应用的联网设置", true),
    Unknown("暂未连上", "暂时无法连接，请重试", true),
    Denied("无权限", "当前账号没有此项权限"),
    Unsupported("不支持", "当前服务不支持此功能"),
    Model("模型不支持", "当前模型未提供此功能"),
    Missing("暂不可用", "当前会话没有可用的目标"),
    NewSession("建聊后", "开始对话后可用"),
    Busy("任务中", "当前任务结束后可用"),
}

internal fun Exception.controlIssue(): ControlIssue =
    when {
        isBotPermissionDenied() -> ControlIssue.Denied
        this is NativeGatewayRpcException && reason == "permission_denied" -> ControlIssue.Denied
        this is NativeGatewayRpcException && code == -32601 -> ControlIssue.Unsupported
        this is ApiException && httpCode in setOf(404, 405, 501) -> ControlIssue.Unsupported
        this is IOException || this is NativeReconnectNeeded -> ControlIssue.Offline
        else -> ControlIssue.Unknown
    }

internal fun privateControlIssue(
    verified: Boolean,
    denied: Boolean,
    canChat: Boolean,
    contract: NativeChatContract?,
    runtime: ProfileCapabilitySnapshot?,
    online: Boolean,
    restricted: Boolean = false,
): ControlIssue? =
    when {
        denied -> ControlIssue.Denied
        restricted -> ControlIssue.Restricted
        !verified -> if (online) ControlIssue.Unknown else ControlIssue.Offline
        !canChat -> ControlIssue.Denied
        contract == null ->
            runtime?.runtimeIssue
                ?: if (online) ControlIssue.Checking else ControlIssue.Offline
        contract != NativeChatContract.SessionAuthority -> ControlIssue.Unsupported
        else -> null
    }

internal fun CachedProbeResult<*>.controlIssue(): ControlIssue? =
    when (this) {
        is CachedProbeResult.Available -> null
        is CachedProbeResult.Denied -> ControlIssue.Denied
        is CachedProbeResult.ResourceUnavailable -> ControlIssue.Missing
        is CachedProbeResult.TransientFailure -> error.controlIssue()
        CachedProbeResult.Unsupported -> ControlIssue.Unsupported
    }

internal fun isDirectoryProbing(
    directoryVerified: Boolean,
    directoryDenied: Boolean,
    directoryError: String,
    directoryLoading: Boolean,
    online: Boolean,
): Boolean =
    online &&
        !directoryVerified &&
        !directoryDenied &&
        (directoryLoading || directoryError.isBlank())

internal data class ChoiceAvailability(
    val realRouteIssue: ControlIssue?,
    val realCatalogIssue: ControlIssue?,
    val routeProbing: Boolean,
    val catalogProbing: Boolean,
)

internal fun resolveChoiceAvailability(
    routeIssue: ControlIssue?,
    routeLoading: Boolean,
    hasCatalog: Boolean,
    rawCatalogIssue: ControlIssue?,
    catalogLoading: Boolean,
): ChoiceAvailability {
    val routeProbing =
        routeIssue == null ||
            routeIssue == ControlIssue.Checking ||
            (routeIssue == ControlIssue.Unknown && routeLoading)
    val realRouteIssue =
        routeIssue?.takeUnless {
            it == ControlIssue.Checking || (it == ControlIssue.Unknown && routeLoading)
        }
    val catalogProbing =
        !hasCatalog &&
            (
                rawCatalogIssue == null ||
                    rawCatalogIssue == ControlIssue.Checking ||
                    (rawCatalogIssue == ControlIssue.Unknown && catalogLoading)
            )
    val realCatalogIssue =
        rawCatalogIssue?.takeUnless {
            it == ControlIssue.Checking || (it == ControlIssue.Unknown && catalogLoading)
        }
    return ChoiceAvailability(
        realRouteIssue = realRouteIssue,
        realCatalogIssue = realCatalogIssue,
        routeProbing = routeProbing,
        catalogProbing = catalogProbing,
    )
}

internal fun resolveFirstTurnHydrating(
    availability: ChoiceAvailability,
    hasSummary: Boolean,
    hasCatalog: Boolean,
): Boolean =
    !hasCatalog &&
        availability.realRouteIssue == null &&
        availability.realCatalogIssue == null &&
        availability.routeProbing &&
        (availability.catalogProbing || !hasSummary)

internal fun resolveExistingChatHydrating(
    hasKnownParams: Boolean,
    hasCatalog: Boolean,
    availability: ChoiceAvailability,
): Boolean =
    !hasKnownParams &&
        !hasCatalog &&
        availability.realRouteIssue == null &&
        availability.realCatalogIssue == null &&
        availability.routeProbing &&
        availability.catalogProbing

internal fun SessionParameterState.withRestrictions(
    route: ControlIssue?,
    catalog: ControlIssue?,
): SessionParameterState {
    val models =
        route ?: modelIssue ?: catalog ?: if (!canSwitchModel) ControlIssue.Unsupported else null
    val levels =
        route ?: reasoningIssue ?: catalog ?: when {
            !canSwitchReasoning -> ControlIssue.Unsupported
            supportedReasoningEfforts.isEmpty() -> ControlIssue.Model
            else -> null
        }
    val fast = route ?: fastIssue ?: if (!canToggleFast) ControlIssue.Model else null
    return copy(
        visible = true,
        modelIssue = models,
        reasoningIssue = levels,
        fastIssue = fast,
        contextIssue = route ?: contextIssue,
        canSwitchModel = canSwitchModel && models == null,
        canSwitchReasoning = canSwitchReasoning && levels == null,
        canToggleFast = canToggleFast && fast == null,
    )
}
