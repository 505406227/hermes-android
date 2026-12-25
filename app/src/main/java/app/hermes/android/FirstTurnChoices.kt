package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first

/** The draft owns the choice until the first submission. No empty chat or profile mutation on selection. */
@Composable
internal fun rememberFirstTurnChoices(
    state: ChatState,
    session: SessionState,
    profile: String,
    authority: Boolean,
    summary: RuntimeSummary?,
    sprint: SprintWorkspaceController,
    features: HermesFeatures,
    profiles: BotProfileStore,
    auth: Int,
    networkRevision: Int,
    onUnauthorized: (Int) -> Unit,
    issue: ControlIssue?,
    recheck: () -> Unit,
    optimisticSnapshot: LastKnownModelSnapshot? = null,
): SessionChoiceControls? {
    if (session.sessionId != null ||
        session.storedSessionId != null ||
        session.observedNative != null ||
        session.placeholderSid ||
        session.hostedRoomKey != null ||
        session.previewUnavailable ||
        session.directoryViewOnly ||
        session.botProfile != profile ||
        session !== state.composer &&
        session.projectStart == null
    ) {
        return null
    }
    val chosen = session.queue.firstTurn
    val preferences = sprint.modelSettings(session, profile)
    val caps = summary?.takeIf { authority }?.firstTurn ?: FirstTurnCapabilities()
    val grant = profiles.avatarGrant(profile)?.takeIf { authority && profiles.canReceiveChat(profile, it) }
    val slot = session.composerSlot
    val start = session.projectStart
    val catalog =
        sprint.modelCatalogFor(profile)?.takeIf {
            grant != null && issue != ControlIssue.Denied
        }
    val rawCatalogIssue = sprint.modelCatalogIssues[profile]
    val routeProbing = issue == null || issue == ControlIssue.Checking || issue == ControlIssue.Unknown
    val catalogProbing =
        catalog == null &&
            (rawCatalogIssue == null || rawCatalogIssue == ControlIssue.Checking || rawCatalogIssue == ControlIssue.Unknown)
    val realRouteIssue = issue?.takeUnless { it == ControlIssue.Checking || it == ControlIssue.Unknown }
    val realCatalogIssue = rawCatalogIssue?.takeUnless { it == ControlIssue.Checking || it == ControlIssue.Unknown }
    val hydrating = routeProbing && (catalogProbing || summary == null)
    val effectiveOptimistic =
        if (chosen == null && catalog == null && realRouteIssue == null && realCatalogIssue == null) {
            optimisticSnapshot
        } else {
            null
        }
    val useOptimisticOrHydrate =
        effectiveOptimistic != null ||
            (chosen == null && catalog == null && hydrating && realRouteIssue == null && realCatalogIssue == null)
    val parameters =
        if (useOptimisticOrHydrate) {
            firstTurnParameters(
                profile = profile,
                caps = caps,
                catalog = catalog,
                chosen = chosen,
                optimisticSnapshot = effectiveOptimistic,
                probing = hydrating,
            )
        } else {
            firstTurnParameters(profile, caps, catalog, chosen)
                .withRestrictions(realRouteIssue, realCatalogIssue)
        }
    var menu by remember(session, slot, auth, grant) { mutableStateOf<SessionMenu?>(null) }

    fun eligible(checkChoice: Boolean = true) =
        state.logged &&
            state.authGeneration == auth &&
            state.current === session &&
            session.sessionId == null &&
            session.composerSlot == slot &&
            session.projectStart === start &&
            session.botProfile == profile &&
            (!checkChoice || session.queue.firstTurn == chosen) &&
            !session.directoryViewOnly &&
            !session.preparingPhonePrompt &&
            session.nativePending == null &&
            session.live == null &&
            !session.holdingQueue

    fun refresh() {
        if (eligible(checkChoice = false) &&
            grant != null &&
            caps.model &&
            issue == null &&
            profiles.canStartChat(profile) &&
            profiles.canReceiveChat(profile, grant)
        ) {
            sprint.loadModelCatalog(
                profile,
                auth,
                force = true,
                readFirstTurnDefault = caps.reasoning,
                onUnauthorized = onUnauthorized,
            )
        }
    }
    LaunchedEffect(session, slot, profile, grant, auth, caps, networkRevision, issue) {
        // A catalog opened in settings may still be loading and contains no draft default.
        // Keep showing cached choices while waiting for that read to finish.
        snapshotFlow { sprint.modelCatalogLoading[profile] == true }.first { !it }
        refresh()
    }

    fun select(next: FirstTurnModel?) {
        if (!eligible()) return
        menu = null
        if (next != null &&
            (
                grant == null ||
                    issue != null ||
                    !sprint.canChangeModel(profile, auth) ||
                    !profiles.canReceiveChat(profile, grant) ||
                    !profiles.canStartChat(profile) ||
                    !next.allowed(profile, caps, sprint.modelCatalogFor(profile))
            )
        ) {
            session.feedback.report(SessionIssue.FirstTurn, "可选模型已变化，请重新选择")
            return
        }
        if (session.saveComposer(session.queue.copy(firstTurn = next))) {
            // Preserve the explicit draft choice across A → B → A. Following the Bot
            // remains a distinct action and never mutates the Bot default.
            chosen?.takeIf { it.valid && it.profile == profile && it.effort != null }?.let {
                preferences.selected(it.provider, it.model, it.effort)
            }
            next?.let { preferences.selected(it.provider, it.model, it.effort) }
            session.projectIssue = null
            session.feedback.resolve(SessionIssue.FirstTurn)
        }
    }
    val loading = sprint.modelCatalogLoading[profile] == true
    val unavailable =
        when {
            chosen == null || loading -> null
            !chosen.allowed(profile, caps, catalog) -> "请重新选择模型或恢复跟随"
            else -> null
        }
    return SessionChoiceControls(
        state = parameters,
        menu = menu,
        catalog = catalog,
        localLibrary = if (menu == SessionMenu.Models && catalog != null) sprint.modelLibrary(profile, auth) else null,
        catalogWatch =
            if (menu == SessionMenu.Models && issue == null && grant != null) {
                sprint.modelCatalogWatch(profile, auth, features, onUnauthorized)
            } else {
                null
            },
        summary = null,
        busy = !eligible(),
        firstTurn = true,
        preferences = preferences,
        recheck = { if (issue == null) refresh() else recheck() },
        loading = loading,
        hydrating = hydrating && catalog == null && realRouteIssue == null && realCatalogIssue == null,
        error = sprint.modelCatalogErrors[profile] ?: unavailable,
        open = { target ->
            if (eligible()) {
                menu = target
            }
        },
        dismiss = { menu = null },
        selectModel = { provider, model ->
            val supported =
                if (caps.reasoning) {
                    sprint.modelCatalogFor(profile)?.effortsFor(provider, model, defaultWhenSilent = true).orEmpty()
                } else {
                    emptyList()
                }
            val effort = preferences.restore(provider, model, efforts = supported).reasoningEffort
            select(FirstTurnModel(profile, provider, model, effort))
        },
        selectEffort = { level ->
            if (parameters.allowsEffort(level)) select(FirstTurnModel(profile, parameters.provider, parameters.model, level))
        },
        resetFirstTurn =
            if (chosen == null) {
                null
            } else {
                { select(null) }
            },
        retry = ::refresh,
    )
}
