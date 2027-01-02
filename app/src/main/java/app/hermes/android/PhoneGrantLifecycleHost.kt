package app.hermes.android

import android.os.Environment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal data class ScopedGrantSessionBinding(
    val sessionId: String?,
    val taskId: String?,
)

internal fun resolveScopedGrantSessionBinding(
    currentSessionBotProfile: String?,
    activeGrantBot: String,
    currentSessionId: String?,
    currentTaskId: String?,
): ScopedGrantSessionBinding =
    if (!currentSessionBotProfile.isNullOrBlank() && currentSessionBotProfile == activeGrantBot) {
        ScopedGrantSessionBinding(
            sessionId = currentSessionId,
            taskId = currentTaskId,
        )
    } else {
        ScopedGrantSessionBinding(
            sessionId = null,
            taskId = null,
        )
    }

@Composable
internal fun PhoneGrantLifecycleHost(
    api: Api,
    dashboardAccount: DashboardAccount?,
    state: ChatState,
    parity: ParityRootState,
    activeGrantBot: String,
    activeGrantBotLabel: String,
) {
    val grantStore = parity.mobileGrantStore
    val coordinator = parity.mobileCoordinator
    val logged = state.logged
    val authGeneration = state.authGeneration
    val gatewayAuthGeneration = api.nativeGateway.authenticationGeneration
    val currentSession = state.current
    val currentSessionBotProfile = currentSession.botProfile
    val currentSessionId = currentSession.sessionId
    val currentTaskId = currentSession.live?.startedAt?.toString()
    val ctx = LocalContext.current
    val hostLifecycle = LocalLifecycleOwner.current.lifecycle
    val phoneLock = remember(ctx) { AndroidPhoneLock(ctx) }
    val latestAccount by rememberUpdatedState(dashboardAccount)
    val latestLifecycle by rememberUpdatedState(hostLifecycle)
    val latestSessionBot by rememberUpdatedState(currentSessionBotProfile)
    val latestActiveBot by rememberUpdatedState(activeGrantBot)
    val latestSessionId by rememberUpdatedState(currentSessionId)
    val latestTaskId by rememberUpdatedState(currentTaskId)
    val scopedBinding =
        resolveScopedGrantSessionBinding(
            currentSessionBotProfile = currentSessionBotProfile,
            activeGrantBot = activeGrantBot,
            currentSessionId = currentSessionId,
            currentTaskId = currentTaskId,
        )

    DisposableEffect(ctx, api, grantStore, coordinator) {
        val binding =
            PhonePermissions.bindSubjectPolicy(
                store = grantStore,
                coordinator = coordinator,
                subjectForFolder = { folder ->
                    val account = latestAccount ?: return@bindSubjectPolicy null
                    if (folder.owner != account.storage.identity) return@bindSubjectPolicy null
                    resolveActiveMobileGrantSubject(ctx, api, account, folder.profile)
                        ?: MobileGrantSubject(
                            serverOrigin = api.origin.toString().trimEnd('/'),
                            accountIdentity = folder.owner,
                            deviceId = folder.deviceId,
                            botProfile = folder.profile,
                        )
                },
                inForeground = { latestLifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
                screenUnlocked = { phoneLock.unlocked() },
                taskId = {
                    resolveScopedGrantSessionBinding(
                        currentSessionBotProfile = latestSessionBot,
                        activeGrantBot = latestActiveBot,
                        currentSessionId = latestSessionId,
                        currentTaskId = latestTaskId,
                    ).taskId
                },
                sessionId = {
                    resolveScopedGrantSessionBinding(
                        currentSessionBotProfile = latestSessionBot,
                        activeGrantBot = latestActiveBot,
                        currentSessionId = latestSessionId,
                        currentTaskId = latestTaskId,
                    ).sessionId
                },
                allowPersistentPrompt = { folder ->
                    val account = latestAccount ?: return@bindSubjectPolicy false
                    folder.owner == account.storage.identity &&
                        resolveActiveMobileGrantSubject(ctx, api, account, folder.profile) != null
                },
                allFilesOsPermissionGranted = {
                    runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
                },
            )
        onDispose { binding.close() }
    }

    DisposableEffect(hostLifecycle) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    PhonePermissions.recheckFilesPolicy()
                }
            }
        hostLifecycle.addObserver(observer)
        onDispose { hostLifecycle.removeObserver(observer) }
    }

    val assistService = PhoneAssistService.active
    val assistRegRevision by MobileRegistration.revision.collectAsState()
    LaunchedEffect(assistRegRevision, dashboardAccount, activeGrantBot) {
        val account = dashboardAccount ?: return@LaunchedEffect
        val reg =
            runCatching { MobileRegistration(ctx, account.storage, activeGrantBot, previous = false) }.getOrNull()
        if (reg != null && (reg.withdrawn || reg.retired)) {
            val folder =
                runCatching { PhoneFolders(ctx).folder(account.storage.identity, activeGrantBot) }.getOrNull()
            if (folder != null) {
                val legacySubject =
                    MobileGrantSubject(
                        serverOrigin = api.origin.toString().trimEnd('/'),
                        accountIdentity = folder.owner,
                        deviceId = folder.deviceId,
                        botProfile = folder.profile,
                    )
                coordinator.revokeSubject(legacySubject)
            }
        }
    }

    val grantRevisionFlow = remember(grantStore) { MutableStateFlow(0L) }
    val grantStoreRevision by grantRevisionFlow.collectAsState()
    DisposableEffect(grantStore) {
        val handle = grantStore.addListener { grantRevisionFlow.update { it + 1L } }
        onDispose {
            handle.close()
            PhoneAssistService.clearAutonomousGuideGrant()
        }
    }

    val stoppedRevision = PhoneAssistService.stoppedAutonomousRevision
    LaunchedEffect(
        assistService,
        dashboardAccount,
        api.origin,
        activeGrantBot,
        activeGrantBotLabel,
        logged,
        authGeneration,
        gatewayAuthGeneration,
        assistRegRevision,
        grantStoreRevision,
        stoppedRevision,
        scopedBinding.taskId,
        scopedBinding.sessionId,
    ) {
        PhoneAssistService.initStoppedAutonomousStore(ctx)
        val account = dashboardAccount
        if (!logged || account == null) {
            PhoneAssistService.clearAutonomousGuideGrant()
            return@LaunchedEffect
        }
        val subjects = resolveAllScreenControlGrantSubjects(ctx, api, account, activeGrantBot)
        val primarySubject =
            if (subjects.isNotEmpty()) {
                resolveScreenControlGrantSubject(ctx, api, account, activeGrantBot) ?: subjects.firstOrNull()
            } else {
                null
            }
        val reconciled =
            if (primarySubject != null) {
                reconcileScreenControlGrants(
                    store = grantStore,
                    coordinator = coordinator,
                    primarySubject = primarySubject,
                    allSubjects = (subjects + primarySubject).distinctBy { it.storageKey() },
                    activeTaskId = scopedBinding.taskId,
                    activeSessionId = scopedBinding.sessionId,
                    pauseStore = PhoneAssistService.autonomousPauses,
                    stoppedKeyCheck = { grant, guide ->
                        isScreenControlGrantStopped(account.storage.identity, activeGrantBot, grant, guide)
                    },
                    onPreserveStopped = { _, _, newGrant, newGuide ->
                        markScreenControlGrantStopped(account.storage.identity, activeGrantBot, newGrant, newGuide)
                    },
                )
            } else {
                null
            }
        if (assistService == null) {
            PhoneAssistService.clearAutonomousGuideGrant()
            return@LaunchedEffect
        }
        val source = GuideSource(account, activeGrantBot, activeGrantBotLabel)
        val syncedPair =
            resolveAutonomousSyncedGrant(
                reconciled = reconciled,
                stoppedKeyCheck = { grant, guide ->
                    isScreenControlGrantStopped(account.storage.identity, activeGrantBot, grant, guide)
                },
            )
        val syncedRecord = syncedPair?.first
        if (syncedRecord == null) {
            PhoneAssistService.clearAutonomousGuideGrant()
            return@LaunchedEffect
        }
        PhoneAssistService.syncAutonomousGuideGrant(
            source = source,
            store = grantStore,
            subjects = subjects,
            primarySubject = primarySubject,
            activeTaskId = scopedBinding.taskId,
            activeSessionId = scopedBinding.sessionId,
            expectedGrant = syncedRecord,
        )
    }
}
