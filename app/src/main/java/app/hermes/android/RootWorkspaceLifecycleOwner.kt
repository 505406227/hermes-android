package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns Root workspace lock/sign-out/401 transitions and Bot creation model catalog handles.
 * Reads `context.cacheDir` at shutdown time so a [Context] wrapper around the Activity works safely.
 */
internal class RootWorkspaceLifecycleOwner(
    private val context: Context,
    private val api: Api,
    private val state: ChatState,
    private val wave2: Wave2WorkspaceController,
    private val sprint: SprintWorkspaceController,
    private val profiles: BotProfileStore,
    private val groups: HostedGroups,
    private val inboxState: RootResultAndInboxState,
    private val saveReadingPosition: (SessionState) -> Unit,
    private val onSignOut: (String?) -> Unit,
    private val clearAssistDraft: () -> Unit,
) {
    fun lockWorkspace() {
        if (!state.logged) return
        saveReadingPosition(state.current)
        state.lockAccount()
        wave2.clearForAccountBoundary(context.cacheDir)
        sprint.clearAll()
        profiles.close()
        groups.close()
        inboxState.clearAll()
        clearAssistDraft()
    }

    fun leaveWorkspace(then: () -> Unit) {
        if (!state.logged) return
        lockWorkspace()
        then()
    }

    fun endSession(
        genAtRequest: Int,
        message: String?,
    ) {
        if (shouldHandle401(genAtRequest, state.authGeneration, state.logged)) {
            leaveWorkspace { onSignOut(message) }
        }
    }

    fun handle401(genAtRequest: Int = state.authGeneration) {
        endSession(genAtRequest, LOGIN_EXPIRED_MESSAGE)
    }

    fun creationModels(owner: String): BotCreationCatalog {
        val auth = state.authGeneration
        return BotCreationCatalog(
            snapshot = sprint.modelCatalogFor(owner),
            loading = sprint.modelCatalogLoading[owner] == true,
            failed = sprint.modelCatalogErrors[owner] != null,
            watch = sprint.modelCatalogWatch(owner, auth, wave2.hermesFeatures(api), ::handle401),
        ) {
            if (state.logged &&
                state.authGeneration == auth &&
                profiles.directoryVerified &&
                profiles.directory?.defaultProfile == owner
            ) {
                sprint.loadModelCatalog(owner, auth, force = true, onUnauthorized = ::handle401)
            }
        }
    }
}

@Composable
internal fun rememberRootWorkspaceLifecycleOwner(
    context: Context,
    activity: MainActivity,
    api: Api,
    state: ChatState,
    wave2: Wave2WorkspaceController,
    sprint: SprintWorkspaceController,
    profiles: BotProfileStore,
    groups: HostedGroups,
    inboxState: RootResultAndInboxState,
    saveReadingPosition: (SessionState) -> Unit,
    onSignOut: (String?) -> Unit,
): RootWorkspaceLifecycleOwner {
    val latestSaveReadingPosition by rememberUpdatedState(saveReadingPosition)
    val latestOnSignOut by rememberUpdatedState(onSignOut)
    return remember(context, activity, api, state, wave2, sprint, profiles, groups, inboxState) {
        RootWorkspaceLifecycleOwner(
            context = context,
            api = api,
            state = state,
            wave2 = wave2,
            sprint = sprint,
            profiles = profiles,
            groups = groups,
            inboxState = inboxState,
            saveReadingPosition = { latestSaveReadingPosition(it) },
            onSignOut = { latestOnSignOut(it) },
            clearAssistDraft = { activity.assistDraft = null },
        )
    }
}

@Composable
internal fun BindWorkspaceLifecycleObservers(
    activity: MainActivity,
    dashboardAccount: DashboardAccount?,
    wave2: Wave2WorkspaceController,
    lifecycleOwner: RootWorkspaceLifecycleOwner,
) {
    val context = LocalContext.current
    val currentContext by rememberUpdatedState(context)
    val lockCurrentWorkspace by rememberUpdatedState(lifecycleOwner::lockWorkspace)
    DisposableEffect(dashboardAccount) {
        val detach = dashboardAccount?.attachView { lockCurrentWorkspace() }
        onDispose { detach?.invoke() }
    }
    DisposableEffect(wave2, activity) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP ||
                    event == Lifecycle.Event.ON_PAUSE &&
                    (
                        wave2.voiceState is VoiceDictationState.Recording ||
                            wave2.voiceState is VoiceDictationState.Transcribing
                    )
                ) {
                    wave2.resetVoiceForSessionSwitch()
                }
            }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            wave2.clearForAccountBoundary(currentContext.cacheDir)
        }
    }
}

@Composable
internal fun BindListeningTtsEffect(
    context: Context,
    accountKey: String,
    state: ChatState,
    wave2: Wave2WorkspaceController,
    onUnauthorized: (Int) -> Unit,
) {
    val latestOnUnauthorized by rememberUpdatedState(onUnauthorized)
    LaunchedEffect(wave2, state.logged, state.authGeneration) {
        if (!state.logged) return@LaunchedEffect
        val gen = state.authGeneration
        ListeningVoiceSettings.switchAccount(context, accountKey)
        wave2.configureListeningServerTts(gen) { latestOnUnauthorized(it) }
    }
}

@Composable
internal fun RootAttachmentCleanupEffect(
    context: Context,
    prefs: SharedPreferences,
    api: Api,
    accountKey: String,
    attachmentStore: ComposerAttachmentStore,
    groups: HostedGroups,
    workgroupStore: WorkgroupDraftStore,
) {
    LaunchedEffect(attachmentStore, api, accountKey) {
        withContext(Dispatchers.IO) {
            try {
                api.sentPhotos()?.prune()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort startup download recovery.
            }
            synchronized(SharedContentInbox.transferLock) {
                val retained =
                    try {
                        LocalDataMigration(context).retainedAttachmentIds() +
                            retainedComposerAttachmentIds(prefs.all) +
                            retainedPendingCameraCaptureAttachmentIds(prefs.all) +
                            groups.attachmentIds() +
                            workgroupStore.attachmentIds()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                if (retained != null) attachmentStore.prune(retained)
            }
        }
    }
}

@Composable
internal fun rememberRootForkLinks(
    context: Context,
    prefs: SharedPreferences,
    accountKey: String,
    state: ChatState,
    routes: List<String>,
): List<SessionForkLink> {
    val forkLinks =
        buildList {
            if (state.logged) {
                for (profile in routes) {
                    key(profile) {
                        val current = state.current.sessionId.takeIf { state.current.botProfile == profile }
                        addAll(
                            rememberSessionForkLinks(
                                branchPrefsFor(context, prefs, accountKey, profile),
                                current,
                            ).map { it.forProfile(profile) },
                        )
                    }
                }
            }
        }
    SideEffect { state.knownForkLinks = forkLinks }
    return forkLinks
}

@Composable
internal fun BindMultiSelectDrawerEffect(
    multiSelectDeleteMode: Boolean,
    drawer: DrawerState,
) {
    LaunchedEffect(multiSelectDeleteMode, drawer) {
        if (multiSelectDeleteMode && !drawer.isOpen) drawer.open()
    }
}

internal fun leaveWorkspaceSelection(
    navigation: MobileNavigation,
    drawer: DrawerState,
    scope: CoroutineScope,
) {
    if (navigation.settingsOrigin?.selecting != true) return
    val returnTo = navigation.returnToSettings()
    if (navigation.workspace == null) navigation.workspace = returnTo
    scope.launch { drawer.snapTo(DrawerValue.Closed) }
}

internal fun revealWorkspaceDestinationChat(
    navigation: MobileNavigation,
    searchState: RootSearchNavigationState,
    drawer: DrawerState,
    scope: CoroutineScope,
) {
    searchState.clearPaletteConversation()
    if (navigation.workspace is HermesWorkspace.SidebarPage) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.snapTo(DrawerValue.Closed) }
    }
    navigation.showLinkedConversation()
}
