package app.hermes.android

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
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
    @param:StringRes val labelRes: Int,
    @param:StringRes val reasonRes: Int,
    val canCheck: Boolean = false,
) {
    Checking(
        label = "加载中",
        reason = "正在加载可用功能",
        labelRes = R.string.parity_menu_loading,
        reasonRes = R.string.chat_misc_control_issue_checking_reason,
    ),
    Offline(
        label = "离线",
        reason = "连接中断，联网后再重试",
        labelRes = R.string.parity_menu_offline,
        reasonRes = R.string.parity_menu_pause_offline,
        canCheck = true,
    ),
    Restricted(
        label = "联网受限",
        reason = "请检查系统对此应用的联网设置",
        labelRes = R.string.parity_menu_restricted,
        reasonRes = R.string.parity_menu_pause_network,
        canCheck = true,
    ),
    Unknown(
        label = "暂未连上",
        reason = "暂时无法连接，请重试",
        labelRes = R.string.parity_menu_unknown,
        reasonRes = R.string.parity_menu_pause_unknown,
        canCheck = true,
    ),
    Denied(
        label = "无权限",
        reason = "当前账号没有此项权限",
        labelRes = R.string.parity_menu_denied,
        reasonRes = R.string.chat_misc_control_issue_denied_reason,
    ),
    Unsupported(
        label = "不支持",
        reason = "当前服务不支持此功能",
        labelRes = R.string.parity_menu_unsupported,
        reasonRes = R.string.chat_misc_control_issue_unsupported_reason,
    ),
    Model(
        label = "模型不支持",
        reason = "当前模型未提供此功能",
        labelRes = R.string.parity_menu_model,
        reasonRes = R.string.chat_misc_control_issue_model_reason,
    ),
    Missing(
        label = "暂不可用",
        reason = "当前会话没有可用的目标",
        labelRes = R.string.parity_menu_missing,
        reasonRes = R.string.chat_misc_control_issue_missing_reason,
    ),
    NewSession(
        label = "建聊后",
        reason = "开始对话后可用",
        labelRes = R.string.parity_menu_after_start,
        reasonRes = R.string.chat_misc_control_issue_new_session_reason,
    ),
    Busy(
        label = "任务中",
        reason = "当前任务结束后可用",
        labelRes = R.string.parity_menu_busy,
        reasonRes = R.string.chat_misc_control_issue_busy_reason,
    ),
    ;

    fun label(resources: Resources): String = resources.getString(labelRes)

    fun reason(resources: Resources): String = resources.getString(reasonRes)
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

@Immutable
internal data class ChatSessionAuthoritySnapshot(
    val activeChatRuntimeSummary: RuntimeSummary?,
    val isPrivateAuthority: Boolean,
    val currentHistoryFingerprint: TranscriptFingerprint?,
    val authoritativeHistoryCurrent: Boolean,
    val privateIssue: ControlIssue?,
    val modelRouteIssue: ControlIssue?,
    val modelGrant: Long?,
    val readableCatalog: ModelCatalogSnapshot?,
    val lastKnownModel: LastKnownModelSnapshot?,
    val activeRouteLoading: Boolean,
    val activeChoiceAvailability: ChoiceAvailability,
    val activeParamState: SessionParameterState?,
    val activeContextSummary: SessionContextSummary?,
)

internal fun resolveActiveSessionParameterState(
    inGroupRoom: Boolean,
    showVerifiedHistory: Boolean,
    activeChatProfile: String?,
    session: SessionState,
    sessionDenied: Boolean,
    isPrivateAuthority: Boolean,
    knownParams: SessionParameterState?,
    readableCatalog: ModelCatalogSnapshot?,
    lastKnownModel: LastKnownModelSnapshot?,
    availability: ChoiceAvailability,
): SessionParameterState? {
    if (inGroupRoom ||
        !showVerifiedHistory ||
        activeChatProfile == null ||
        session.sessionId == null ||
        session.placeholderSid ||
        session.previewUnavailable ||
        session.directoryViewOnly ||
        sessionDenied
    ) {
        return null
    }
    val known = knownParams?.takeIf { isPrivateAuthority || readableCatalog != null }
    val realCatalogIssue = availability.realCatalogIssue
    val realRouteIssue = availability.realRouteIssue
    val base =
        known?.forCatalog(readableCatalog)
            ?: lastKnownModel?.toOptimisticParameters(
                canSwitchModel = false,
                canSwitchReasoning = false,
            )
            ?: SessionParameterState()
    return if (known == null && lastKnownModel == null && realRouteIssue == null && realCatalogIssue == null) {
        base
    } else {
        base.withRestrictions(realRouteIssue, realCatalogIssue)
    }
}

internal fun resolveActiveContextSummary(
    isPrivateAuthority: Boolean,
    candidate: SessionContextSummary?,
    activeParamState: SessionParameterState?,
): SessionContextSummary? =
    if (isPrivateAuthority) {
        candidate?.takeIf { it.belongsToModel(activeParamState?.model.orEmpty()) }
    } else {
        null
    }

internal fun resolveChatSessionAuthority(
    port: ChatSessionControlPort,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    uiAuth: Int,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean =
        port.access.canDisplayProfile(session.botProfile) && !port.access.isSessionDenied(session),
    activeChatProfile: String? = session.botProfile ?: port.profiles.directory?.defaultProfile,
): ChatSessionAuthoritySnapshot {
    val profiles = port.profiles
    val chatContracts = port.chatContracts
    val capabilitySnapshots = port.capabilitySnapshots
    val sprint = port.sprint
    val taskAccess = port.taskAccess
    val access = port.access
    val networkOnline = port.networkOnline
    val networkRestricted = port.networkRestricted
    val activeChatRuntimeSummary =
        activeChatProfile
            ?.takeIf { showSessionHistory }
            ?.let { capabilitySnapshots[it] }
            ?.takeIf { !it.runtimeLoading && it.runtimeError == null }
            ?.runtimeSummary
            ?.takeIf { it.hasContent }
    val isPrivateAuthority =
        currentRoom == null &&
            showVerifiedHistory &&
            !session.previewUnavailable &&
            !session.directoryViewOnly &&
            activeChatProfile != null &&
            !taskAccess.sessionHidden(activeChatProfile, session.sessionId) &&
            !taskAccess.sessionHidden(activeChatProfile, session.storedSessionId) &&
            access.canChat(activeChatProfile) &&
            isPrivateAuthorityContract(chatContracts[activeChatProfile])
    val currentHistoryFingerprint =
        if (activeChatProfile != null) {
            session.historySessionId
                ?.takeIf(String::isNotBlank)
                ?.let { sid -> port.historyFingerprint(profileSessionKey(activeChatProfile, sid)) }
        } else {
            null
        }
    val authoritativeHistoryCurrent =
        isPrivateAuthority &&
            session.sessionId != null &&
            !session.showingPreview &&
            session.forkPreview.isEmpty() &&
            session.historyRequest == null &&
            !session.replaceHistoryOnNextFetch &&
            currentHistoryFingerprint != null &&
            session.appliedHistory == currentHistoryFingerprint
    val privateIssue =
        activeChatProfile?.let { profile ->
            privateControlIssue(
                profiles.directoryVerified,
                profiles.directoryDenied,
                access.canChat(profile),
                chatContracts[profile],
                capabilitySnapshots[profile],
                networkOnline,
                restricted = networkRestricted,
            )
        }
    val modelRouteIssue = privateIssue ?: if (!networkOnline) ControlIssue.Offline else null
    val sessionDenied = access.isSessionDenied(session)
    val modelGrant =
        activeChatProfile?.let { profile ->
            profiles.avatarGrant(profile)?.takeIf { grant ->
                currentRoom == null &&
                    showVerifiedHistory &&
                    !session.previewUnavailable &&
                    !session.directoryViewOnly &&
                    !sessionDenied &&
                    isPrivateAuthorityContract(chatContracts[profile]) &&
                    profiles.canReceiveChat(profile, grant)
            }
        }
    val readableCatalog =
        sprint.modelCatalogFor(activeChatProfile, uiAuth)?.takeIf {
            modelGrant != null &&
                modelRouteIssue != ControlIssue.Denied &&
                sprint.sessionParameters[session.key]?.modelIssue != ControlIssue.Denied
        }
    val lastKnownModel = activeChatProfile?.let(sprint::lastKnownModel)
    val directoryProbing =
        isDirectoryProbing(
            directoryVerified = profiles.directoryVerified,
            directoryDenied = profiles.directoryDenied,
            directoryError = profiles.directoryError,
            directoryLoading = profiles.directoryLoading,
            online = networkOnline,
        )
    val activeCatalogLoading = activeChatProfile?.let { sprint.modelCatalogLoading[it] == true } == true
    val activeRouteLoading =
        if (!profiles.directoryVerified) {
            directoryProbing
        } else {
            activeChatProfile?.let { capabilitySnapshots[it]?.runtimeLoading == true } == true
        }
    val activeRawCatalogIssue = activeChatProfile?.let { sprint.modelCatalogIssues[it] }
    val activeChoiceAvailability =
        resolveChoiceAvailability(
            routeIssue = modelRouteIssue,
            routeLoading = activeRouteLoading,
            hasCatalog = readableCatalog != null,
            rawCatalogIssue = activeRawCatalogIssue,
            catalogLoading = activeCatalogLoading,
        )
    val activeParamState =
        resolveActiveSessionParameterState(
            inGroupRoom = currentRoom != null,
            showVerifiedHistory = showVerifiedHistory,
            activeChatProfile = activeChatProfile,
            session = session,
            sessionDenied = sessionDenied,
            isPrivateAuthority = isPrivateAuthority,
            knownParams = sprint.sessionParameters[session.key],
            readableCatalog = readableCatalog,
            lastKnownModel = lastKnownModel,
            availability = activeChoiceAvailability,
        )
    val activeContextSummary =
        resolveActiveContextSummary(
            isPrivateAuthority = isPrivateAuthority,
            candidate = sprint.contextSummaries[session.key],
            activeParamState = activeParamState,
        )
    return ChatSessionAuthoritySnapshot(
        activeChatRuntimeSummary = activeChatRuntimeSummary,
        isPrivateAuthority = isPrivateAuthority,
        currentHistoryFingerprint = currentHistoryFingerprint,
        authoritativeHistoryCurrent = authoritativeHistoryCurrent,
        privateIssue = privateIssue,
        modelRouteIssue = modelRouteIssue,
        modelGrant = modelGrant,
        readableCatalog = readableCatalog,
        lastKnownModel = lastKnownModel,
        activeRouteLoading = activeRouteLoading,
        activeChoiceAvailability = activeChoiceAvailability,
        activeParamState = activeParamState,
        activeContextSummary = activeContextSummary,
    )
}
