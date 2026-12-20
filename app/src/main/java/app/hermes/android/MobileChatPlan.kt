package app.hermes.android

/** The selected conversation controls where confirmation is visible. The connector authenticates only the Bot. */
internal class MobileChatPlan(
    val owner: DashboardAccount,
    val profile: String,
    val access: PhoneProfileAccess,
    val label: String,
    val available: () -> Boolean,
    private val destination: () -> MobileChatDestination?,
) {
    private var used = false

    fun open(account: DashboardAccount): MobileChatDestination? {
        if (owner !== account || used || !access.current || !available()) return null
        used = true
        return destination()?.takeIf { it.session.botProfile == profile && it.session.hostedRoomKey == null }
    }
}

internal class MobileChatDestination(
    val session: SessionState,
    val visible: () -> Boolean,
)

internal fun planMobileChat(
    account: DashboardAccount,
    profile: String,
    state: ChatState,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    inSettings: () -> Boolean,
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
        state.logged && state.authGeneration == generation && access.current &&
            profiles.canStartChat(profile) && profiles.avatarGrant(profile) == grant && !sprint.isDirectoryDenied(profile)

    fun eligible(session: SessionState) =
        session.botProfile == profile && session.hostedRoomKey == null && !session.directoryViewOnly &&
            !session.previewUnavailable && privateSession(session)

    if (!authorized() || !inSettings()) return null
    val existing = original.takeIf(::eligible)
    val evidence = mutableMapOf<String, DeliveryPermission>()
    fun permitted(session: SessionState): Boolean {
        if (!eligible(session)) return false
        // A draft gains its physical session after the first send. Keep each observed alias bound
        // to its initial grant even if the selected Bot is removed and immediately restored.
        return synchronized(evidence) {
            for (id in listOfNotNull(session.sessionId, session.storedSessionId, session.confirmedRealSid)) {
                evidence.getOrPut(id) { sprint.captureDeliveryAccess(profile, id) }
            }
            evidence.values.all { it() }
        }
    }

    fun available() = authorized() && inSettings() && state.current === original &&
        (existing?.let(::permitted) ?: privateDraft())
    if (!available()) return null
    return MobileChatPlan(
        account,
        profile,
        access,
        if (existing == null || existing === state.composer) "前往 $profile 的新私聊" else "回到 $profile 的当前私聊",
        ::available,
    ) {
        if (!available()) return@MobileChatPlan null
        val chosen = existing ?: state.composerFor(profile)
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
