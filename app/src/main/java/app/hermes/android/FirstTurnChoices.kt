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
    val caps = summary?.takeIf { authority }?.firstTurn ?: FirstTurnCapabilities()
    val grant = if (profiles.canStartChat(profile)) profiles.profileGrant(profile) else null
    val slot = session.composerSlot
    val start = session.projectStart
    val catalog = sprint.modelCatalogs[profile]?.takeIf { grant != null && issue != ControlIssue.Denied }
    val catalogIssue = sprint.modelCatalogIssues[profile] ?: if (catalog == null) ControlIssue.Checking else null
    val parameters =
        firstTurnParameters(profile, caps, catalog, chosen)
            .withRestrictions(issue, catalogIssue)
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
        if (eligible(checkChoice = false) && grant != null && caps.model && issue == null && profiles.canReceiveChat(profile, grant)) {
            sprint.loadModelCatalog(
                profile, auth, force = true, readFirstTurnDefault = caps.reasoning, onUnauthorized = onUnauthorized,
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
                    sprint.modelCatalogIssues[profile] != null ||
                    !profiles.canReceiveChat(profile, grant) ||
                    !profiles.canStartChat(profile) ||
                    !next.allowed(profile, caps, sprint.modelCatalogs[profile])
            )
        ) {
            session.feedback.report(SessionIssue.FirstTurn, "可选模型已变化，请重新选择")
            return
        }
        if (session.saveComposer(session.queue.copy(firstTurn = next))) {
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
        catalogWatch = if (menu == SessionMenu.Models) sprint.modelCatalogWatch(profile, auth, features, onUnauthorized) else null,
        summary = null,
        busy = !eligible(),
        firstTurn = true,
        recheck = { if (issue == null) refresh() else recheck() },
        loading = loading,
        error = sprint.modelCatalogErrors[profile] ?: unavailable,
        open = { target ->
            if (eligible()) {
                menu = target
            }
        },
        dismiss = { menu = null },
        selectModel = { provider, model -> select(FirstTurnModel(profile, provider, model)) },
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
