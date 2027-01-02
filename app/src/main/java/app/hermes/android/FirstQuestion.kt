package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.UUID

private const val QUESTION_PREFIX = "setup-question:"

internal val SharedContentBatch.isFirstQuestion: Boolean
    get() = id.startsWith(QUESTION_PREFIX) && attachments.isEmpty()

/** Do not replace another question, a pending attachment, or a newer version of the same text. */
internal fun SharedContentLedger.reviseQuestion(
    before: SharedContentBatch?,
    text: String,
): SharedContentLedger? {
    if (text.isBlank() || before?.isFirstQuestion == false) return null
    if (before == null) {
        val created = SharedContentBatch(QUESTION_PREFIX + UUID.randomUUID(), emptyList(), text)
        return record(created.id).copy(batches = batches + created)
    }
    if (batches.singleOrNull { it.id == before.id } != before) return null
    return copy(batches = batches.map { if (it == before) it.copy(text = text) else it })
}

@Composable
internal fun FirstQuestion(
    inbox: SharedContentInbox?,
    modifier: Modifier = Modifier,
    allowCreate: Boolean = false,
) {
    if (inbox == null) return
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val focus = LocalFocusManager.current
    val saved = inbox.firstQuestion
    var editing by remember(saved?.id) { mutableStateOf(false) }
    var value by remember(saved) { mutableStateOf(saved?.text.orEmpty()) }
    var problem by remember(saved) { mutableStateOf(false) }

    fun close() {
        value = saved?.text.orEmpty()
        problem = false
        editing = false
        focus.clearFocus()
    }

    if (!editing && saved == null) {
        if (!allowCreate) return
        TextButton(
            onClick = { editing = true },
            modifier = modifier.fillMaxWidth().testTag("setup-write"),
        ) { Text(ShareText.WRITE.localized(context, locale)) }
        return
    }
    BackHandler(enabled = editing, onBack = ::close)
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (editing) {
                OutlinedTextField(
                    value,
                    onValueChange = {
                        value = it
                        problem = false
                    },
                    label = { Text(ShareText.QUESTION.localized(context, locale)) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth().testTag("setup-question"),
                )
                Text(ShareText.CHOOSE_LATER.localized(context, locale), style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth()) {
                    TextButton(
                        onClick = ::close,
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.parity_action_cancel)) }
                    HermesButton(
                        text = ShareText.SAVE_HERE.localized(context, locale),
                        onClick = {
                            if (inbox.saveFirstQuestion(saved, value)) {
                                editing = false
                                focus.clearFocus()
                            } else {
                                problem = true
                            }
                        },
                        enabled = value.isNotBlank(),
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.weight(2f).testTag("setup-save-question"),
                    )
                }
            } else if (saved != null) {
                Text(ShareText.SAVED.localized(context, locale), style = MaterialTheme.typography.labelLarge)
                Text(saved.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(Modifier.fillMaxWidth()) {
                    TextButton(
                        onClick = { editing = true },
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.parity_action_edit)) }
                    TextButton(
                        onClick = { problem = !inbox.removeFirstQuestion(saved) },
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.parity_action_delete)) }
                }
            }
            if (problem) Text(ShareText.UPDATE.localized(context, locale), color = MaterialTheme.colorScheme.error)
        }
    }
}

internal data class FirstQuestionPlacementContext(
    val questionAuth: Int,
    val currentAuth: Int,
    val hasDashboardAccount: Boolean,
    val dashboardAccountCurrent: Boolean,
    val logged: Boolean,
    val restored: Boolean,
    val queueRestoreReady: Boolean,
    val directoryVerified: Boolean,
    val singleSiteWorkspace: Boolean,
    val canChatProfile: Boolean,
    val canEditTarget: Boolean,
    val isCurrentComposer: Boolean,
    val isCurrentSession: Boolean,
    val hasComposerDraft: Boolean,
    val hasLiveTurn: Boolean,
    val hasNativePending: Boolean,
    val stale: Boolean,
    val placeholderSid: Boolean,
    val hasHostedRoomKey: Boolean,
    val draftHasGroupRoom: Boolean,
    val hasSessionId: Boolean,
    val externalChannel: Boolean,
) {
    val canPlaceDirectly: Boolean
        get() =
            hasDashboardAccount &&
                dashboardAccountCurrent &&
                questionAuth == currentAuth &&
                logged &&
                restored &&
                queueRestoreReady &&
                directoryVerified &&
                singleSiteWorkspace &&
                canChatProfile &&
                canEditTarget &&
                isCurrentComposer &&
                isCurrentSession &&
                !hasComposerDraft &&
                !hasLiveTurn &&
                !hasNativePending &&
                !stale &&
                !placeholderSid &&
                !hasHostedRoomKey &&
                !draftHasGroupRoom &&
                !hasSessionId &&
                !externalChannel
}

internal class FirstQuestionPlacementState(
    val question: SharedContentBatch?,
    val questionAuth: Int,
) {
    var chooseQuestion by mutableStateOf<Boolean?>(null)
        private set

    fun matchesAuth(currentAuth: Int): Boolean = questionAuth == currentAuth

    fun requestChoose() {
        if (question != null) chooseQuestion = true
    }

    fun postpone() {
        chooseQuestion = false
    }

    fun isVisible(
        restored: Boolean,
        queueRestoreReady: Boolean,
        onChatPage: Boolean,
        workspaceOpen: Boolean,
        inGroupRoom: Boolean,
    ): Boolean =
        question != null &&
            queueRestoreReady &&
            restored &&
            onChatPage &&
            !workspaceOpen &&
            !inGroupRoom

    fun isDirect(
        visible: Boolean,
        canPlace: Boolean,
    ): Boolean = visible && canPlace

    fun isInline(
        visible: Boolean,
        direct: Boolean,
    ): Boolean = visible && (chooseQuestion == false || (chooseQuestion == null && direct))

    fun showPicker(
        inline: Boolean,
        restored: Boolean,
        onChatPage: Boolean,
        workspaceOpen: Boolean,
        directoryVerified: Boolean,
    ): Boolean =
        !inline &&
            chooseQuestion != false &&
            restored &&
            onChatPage &&
            !workspaceOpen &&
            (directoryVerified || chooseQuestion == true)
}

@Composable
internal fun rememberFirstQuestionPlacementState(
    question: SharedContentBatch?,
    authGeneration: Int,
): FirstQuestionPlacementState =
    remember(question?.id, authGeneration) {
        FirstQuestionPlacementState(question = question, questionAuth = authGeneration)
    }

@Stable
internal class FirstQuestionPlacementUi(
    val host: FirstQuestionPlacementState,
    val shareLocale: HermesLocale,
    val visible: Boolean,
    val direct: Boolean,
    val inline: Boolean,
    private val canPlaceAction: (SessionState) -> Boolean,
    private val accountLabelAction: () -> String,
    private val showPickerAction: () -> Boolean,
) {
    fun canPlace(target: SessionState): Boolean = canPlaceAction(target)

    fun shareAccountLabel(): String = accountLabelAction()

    fun showPicker(): Boolean = showPickerAction()
}

@Composable
internal fun FirstQuestionPlacementUi.Banner(
    sharedContent: SharedContentInbox?,
    session: SessionState,
    state: ChatState,
) {
    FirstQuestionBannerHost(
        placement = host,
        sharedContent = sharedContent,
        visible = inline,
        direct = direct,
        shareLocale = shareLocale,
        accountLabel = ::shareAccountLabel,
        session = session,
        state = state,
        canPlace = ::canPlace,
    )
}

@Composable
internal fun evaluateFirstQuestionPlacement(
    activity: MainActivity,
    directory: DirectoryReadHandle,
    activeTarget: ActiveChatSessionTarget,
    sharedContent: SharedContentInbox?,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    groups: HostedGroups,
    navigation: MobileNavigation,
): FirstQuestionPlacementUi =
    evaluateFirstQuestionPlacement(
        sharedContent = sharedContent,
        dashboard = activity.dashboard,
        identity = identity,
        workspace = workspace,
        groups = groups,
        accountInfo = directory.environment.connectionState.accountInfo,
        navigation = navigation,
        session = activeTarget.session,
        currentRoom = activeTarget.room,
    )

@Composable
internal fun evaluateFirstQuestionPlacement(
    sharedContent: SharedContentInbox?,
    dashboard: DashboardSessions,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    groups: HostedGroups,
    accountInfo: AuthAccountInfo?,
    navigation: MobileNavigation,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
): FirstQuestionPlacementUi {
    val state = identity.state
    val api = identity.api
    val dashboardAccount = identity.dashboardAccount
    val profiles = workspace.profiles
    val access = workspace.access
    val firstQuestion = sharedContent?.batches?.firstOrNull { it.isFirstQuestion }
    val firstQuestionHost = rememberFirstQuestionPlacementState(firstQuestion, state.authGeneration)
    val context = LocalContext.current
    val shareLocale = LocalHermesLocale.current

    fun shareAccountLabel(): String = formatShareAccount(api.origin, api.userId, accountInfo, context, shareLocale)

    fun canPlaceQuestion(target: SessionState): Boolean =
        FirstQuestionPlacementContext(
            questionAuth = firstQuestionHost.questionAuth,
            currentAuth = state.authGeneration,
            hasDashboardAccount = dashboardAccount != null,
            dashboardAccountCurrent = dashboard.account === dashboardAccount,
            logged = state.logged,
            restored = state.restored,
            queueRestoreReady = state.queueRestoreReady,
            directoryVerified = profiles.directoryVerified,
            singleSiteWorkspace = dashboard.servers.none { it.origin != api.origin },
            canChatProfile = access.canChat(target.botProfile),
            canEditTarget = access.canEditTarget(target),
            isCurrentComposer = target === state.composer,
            isCurrentSession = state.current === target,
            hasComposerDraft = target.hasComposerDraft,
            hasLiveTurn = target.live != null,
            hasNativePending = target.nativePending != null,
            stale = target.stale,
            placeholderSid = target.placeholderSid,
            hasHostedRoomKey = target.hostedRoomKey != null,
            draftHasGroupRoom = groups.roomForDraft(target.composerSlot) != null,
            hasSessionId = target.sessionId != null,
            externalChannel = isExternalChannelSource(target.sourceChannel),
        ).canPlaceDirectly

    val questionVisible =
        firstQuestionHost.isVisible(
            restored = state.restored,
            queueRestoreReady = state.queueRestoreReady,
            onChatPage = navigation.page == HomePage.Chat,
            workspaceOpen = navigation.workspace != null,
            inGroupRoom = currentRoom != null,
        )
    val directQuestion = firstQuestionHost.isDirect(questionVisible, canPlaceQuestion(session))
    val inlineQuestion = firstQuestionHost.isInline(questionVisible, directQuestion)

    fun showPicker(): Boolean =
        firstQuestionHost.showPicker(
            inline = inlineQuestion,
            restored = state.restored,
            onChatPage = navigation.page == HomePage.Chat,
            workspaceOpen = navigation.workspace != null,
            directoryVerified = profiles.directoryVerified,
        )

    return FirstQuestionPlacementUi(
        host = firstQuestionHost,
        shareLocale = shareLocale,
        visible = questionVisible,
        direct = directQuestion,
        inline = inlineQuestion,
        canPlaceAction = ::canPlaceQuestion,
        accountLabelAction = ::shareAccountLabel,
        showPickerAction = ::showPicker,
    )
}

@Composable
internal fun FirstQuestionBannerHost(
    placement: FirstQuestionPlacementState,
    sharedContent: SharedContentInbox?,
    visible: Boolean,
    direct: Boolean,
    shareLocale: HermesLocale,
    accountLabel: () -> String,
    session: SessionState,
    state: ChatState,
    canPlace: (SessionState) -> Boolean,
) {
    if (!visible) return
    val question = placement.question ?: return
    if (sharedContent == null) return
    val context = LocalContext.current
    val destination =
        if (direct) {
            shareLocale.questionDestination(accountLabel(), session.botProfile, context)
        } else {
            ShareText.SAVED.localized(context, shareLocale)
        }
    ReadyQuestion(
        question = question,
        destination = destination,
        add =
            if (!direct) {
                null
            } else {
                {
                    if (canPlace(session)) {
                        sharedContent.place(question, state, session, canEdit = canPlace)
                    }
                }
            },
        choose = placement::requestChoose,
        remove = { sharedContent.removeFirstQuestion(question) },
    )
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun ReadyQuestion(
    question: SharedContentBatch,
    destination: String,
    add: (() -> Unit)?,
    choose: () -> Unit,
    remove: () -> Unit,
) {
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("setup-ready"),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Text(destination, style = MaterialTheme.typography.labelLarge)
            Text(question.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            FlowRow(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                TextButton(onClick = remove) { Text(stringResource(R.string.parity_action_delete)) }
                if (add != null) {
                    TextButton(onClick = choose) { Text(ShareText.CHANGE.localized(context, locale)) }
                }
                HermesButton(
                    text = if (add == null) ShareText.CHOOSE.localized(context, locale) else ShareText.ADD.localized(context, locale),
                    onClick = add ?: choose,
                    style = HermesButtonStyle.Tonal,
                    modifier = Modifier.testTag("setup-add-question"),
                )
            }
        }
    }
}
