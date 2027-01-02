package app.hermes.android

import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** The selected conversation controls where confirmation is visible. The connector authenticates only the Bot. */
internal class MobileChatPlan(
    val owner: DashboardAccount,
    val profile: String,
    val access: PhoneProfileAccess,
    val label: String,
    val available: () -> Boolean,
    val newChat: Boolean = false,
    private val destination: () -> MobileChatDestination?,
) {
    private var used = false

    fun open(account: DashboardAccount): MobileChatDestination? {
        if (owner !== account || used || !access.current || !available()) return null
        used = true
        return destination()?.takeIf {
            it.session.botProfile == profile &&
                it.session.hostedRoomKey == null &&
                (!newChat || it.session.mobileDraftEligible())
        }
    }
}

internal class MobileChatDestination(
    val session: SessionState,
    val visible: () -> Boolean,
)

/** Preserve any text and attachments in the Bot's private draft. Never take over pending sends. */
internal fun SessionState.mobileDraftEligible(): Boolean =
    hostedRoomKey == null &&
        sessionId == null &&
        storedSessionId == null &&
        confirmedRealSid == null &&
        lastCreateKey.isBlank() &&
        live == null &&
        nativePending == null &&
        projectStart == null &&
        !directoryViewOnly &&
        !previewUnavailable &&
        (queue.entries.isEmpty() || onlySavedFirstDrafts) &&
        queue.steering == null

internal sealed interface MobileActionHost {
    fun matches(navigation: MobileNavigation): Boolean

    class SettingsSheet(
        val settings: HermesWorkspace.Settings,
        val managementPage: String,
    ) : MobileActionHost {
        override fun matches(navigation: MobileNavigation): Boolean =
            navigation.overlay == null &&
                navigation.workspace === settings &&
                navigation.managementPage.value == managementPage
    }

    class GrantsPage(
        val page: NavigationOverlay.Page,
        val underlyingWorkspace: HermesWorkspace?,
    ) : MobileActionHost {
        init {
            require(page.route == ParityRoute.MobileGrants)
        }

        override fun matches(navigation: MobileNavigation): Boolean =
            navigation.overlay === page &&
                navigation.workspace === underlyingWorkspace
    }

    companion object {
        fun capture(
            navigation: MobileNavigation,
            profile: String,
        ): MobileActionHost? {
            val overlayPage = navigation.overlay as? NavigationOverlay.Page
            if (overlayPage != null) {
                if (overlayPage.route != ParityRoute.MobileGrants) return null
                if (overlayPage.profile != null && overlayPage.profile != profile) return null
                return GrantsPage(overlayPage, navigation.workspace)
            }
            if (navigation.overlay != null) return null
            val settings = navigation.workspace as? HermesWorkspace.Settings ?: return null
            return SettingsSheet(settings, navigation.managementPage.value)
        }
    }
}

internal fun planMobileChat(
    account: DashboardAccount,
    profile: String,
    newChat: Boolean,
    state: ChatState,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    inHost: () -> Boolean,
    inChat: () -> Boolean,
    privateSession: (SessionState) -> Boolean,
    privateDraft: () -> Boolean,
    reveal: () -> Unit,
): MobileChatPlan? {
    val generation = state.authGeneration
    val access = account.api.nativeGateway.phoneProfileAccess(profile)
    val grant = profiles.avatarGrant(profile) ?: return null
    val original = state.current

    fun authorized() =
        state.logged &&
            state.authGeneration == generation &&
            access.current &&
            profiles.canStartChat(profile) &&
            profiles.avatarGrant(profile) == grant &&
            !sprint.isDirectoryDenied(profile)

    fun eligible(session: SessionState) =
        session.botProfile == profile &&
            session.hostedRoomKey == null &&
            !session.directoryViewOnly &&
            !session.previewUnavailable &&
            privateSession(session)

    if (!authorized() || !inHost()) return null
    val existing =
        if (newChat) {
            null
        } else {
            original.takeIf {
                it !== state.composer &&
                    it.sessionId != null &&
                    !it.placeholderSid &&
                    it.attachmentState != AttachmentState.Unattachable &&
                    eligible(it)
            } ?: return null
        }
    val evidence = mutableMapOf<String, DeliveryPermission>()

    fun permitted(session: SessionState): Boolean {
        if (!eligible(session)) return false
        // A draft gains its physical session after the first send. Keep each observed alias bound
        // to its initial grant even if the selected Bot is removed and immediately restored.
        return synchronized(evidence) {
            for (id in listOfNotNull(
                session.sessionId,
                session.storedSessionId,
                session.confirmedRealSid,
            )) {
                evidence.getOrPut(id) { sprint.captureDeliveryAccess(profile, id) }
            }
            evidence.values.all { it() }
        }
    }

    fun available() =
        authorized() &&
            inHost() &&
            state.current === original &&
            (
                existing?.let(::permitted)
                    ?: (
                        privateDraft() &&
                            (
                                state.composer.botProfile != profile ||
                                    state.composer.mobileDraftEligible()
                            )
                    )
            )
    if (!available()) return null
    return MobileChatPlan(
        account,
        profile,
        access,
        if (newChat) "新私聊" else "当前私聊",
        ::available,
        newChat,
    ) {
        if (!available()) return@MobileChatPlan null
        if (newChat) original.flushEditorDraft()
        val chosen = existing ?: state.composerFor(profile)
        if (newChat && !chosen.mobileDraftEligible()) return@MobileChatPlan null
        if (!permitted(chosen)) return@MobileChatPlan null
        if (existing == null) {
            state.nextBot = profile
            state.openComposer()
        }
        reveal()
        MobileChatDestination(chosen) {
            authorized() && inChat() && state.current === chosen && permitted(chosen)
        }
    }
}

internal fun hasNoBlockingMobileModal(
    paletteVisible: Boolean,
    hasReview: Boolean,
    hasStopRequest: Boolean,
    showResults: Boolean,
    hasOpenResult: Boolean,
): Boolean = !paletteVisible && !hasReview && !hasStopRequest && !showResults && !hasOpenResult

internal fun showMobileActionNoticeIfLogged(
    state: ChatState,
    notice: String,
) {
    if (state.logged) state.hint = notice
}

@Composable
internal fun rememberRootMobileActionChat(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    groups: HostedGroups,
    homeNav: RootHomeNavigationOwner,
): MobileActionChat? =
    rememberRootMobileActionChat(
        identity = identity,
        workspace = workspace,
        groups = groups,
        navigation = homeNav.navigation,
        parity = homeNav.parity,
        inboxState = homeNav.inboxState,
        drawer = homeNav.drawer,
        revealDestinationChat = homeNav::revealDestinationChat,
    )

@Composable
internal fun rememberRootMobileActionChat(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    groups: HostedGroups,
    navigation: MobileNavigation,
    parity: ParityRootState,
    inboxState: RootResultAndInboxState,
    drawer: DrawerState,
    revealDestinationChat: () -> Unit,
): MobileActionChat? {
    val state = identity.state
    val dashboardAccount = identity.dashboardAccount
    val latestRevealDestinationChat by rememberUpdatedState(revealDestinationChat)
    return rememberMobileActionChat(
        dashboardAccount,
        notice = { showMobileActionNoticeIfLogged(state, it) },
    ) { profile, newChat ->
        val owner = dashboardAccount ?: return@rememberMobileActionChat null
        val host = MobileActionHost.capture(navigation, profile) ?: return@rememberMobileActionChat null

        fun noBlockingModal(): Boolean =
            hasNoBlockingMobileModal(
                paletteVisible = parity.commandPaletteController.visible,
                hasReview = parity.review != null,
                hasStopRequest = parity.stopRequest != null,
                showResults = inboxState.showResults,
                hasOpenResult = inboxState.openResult != null,
            )
        planMobileChat(
            owner,
            profile,
            newChat,
            state,
            workspace.profiles,
            workspace.sprint,
            inHost = { host.matches(navigation) && noBlockingModal() },
            inChat = {
                navigation.workspace == null &&
                    navigation.page == HomePage.Chat &&
                    navigation.overlay == null &&
                    noBlockingModal()
            },
            privateSession = {
                workspace.access.canEditTarget(it) &&
                    !workspace.access.isSessionDenied(it) &&
                    groups.roomForDraft(it.composerSlot) == null
            },
            privateDraft = { groups.roomForDraft(state.privateDraftSlot(profile)) == null },
        ) {
            if (!host.matches(navigation)) return@planMobileChat
            if (host is MobileActionHost.GrantsPage) {
                if (!navigation.closeMatchingOverlay(host.page)) return@planMobileChat
            }
            identity.botPreferences.select(profile)
            workspace.persistence.persist()
            workspace.wave2.closeSplit()
            if (drawer.currentValue != DrawerValue.Closed || drawer.targetValue != DrawerValue.Closed) {
                identity.scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
            }
            latestRevealDestinationChat()
        }
    }
}
