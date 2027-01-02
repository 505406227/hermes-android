package app.hermes.android

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon

@Composable
internal fun RootSettingsWorkspacePage(
    page: HermesWorkspace.Settings,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    botCreator: DashboardBotCreator,
    accountSwitch: RootAccountSwitchCoordinator,
    navigation: MobileNavigation,
    sessionNavigation: SessionNavigationCoordinator,
    displaySettings: TranscriptDisplaySettings,
    themePreferences: HermesThemePreferences,
    parity: ParityRootState,
    dashboard: DashboardSessions,
    loginTabs: LoginTabs,
    savedLogins: Set<String>?,
    onSwitchServer: () -> Unit,
    onClaimLegacy: (() -> Unit)?,
    settingsHomeScroll: ScrollState,
    onChangeMode: (UsageMode) -> Unit,
) {
    val state = identity.state
    val api = identity.api
    val accountKey = identity.accountKey
    val taskAccess = workspace.taskAccess
    val profiles = workspace.profiles
    val sprint = workspace.sprint
    val wave2 = workspace.wave2
    val botPreferences = identity.botPreferences
    val connectionState = directory.environment.connectionState
    val lifecycle = workspace.lifecycle
    val chatConnections = directory.environment.chatConnections
    val chatContracts = workspace.chatContracts
    val capabilitySnapshots = directory.environment.capabilitySnapshots
    val networkRevision = directory.environment.networkRoute.networkRevision
    val directoryOwner = directory.directoryOwner
    val minimal = botPreferences.activeMode == UsageMode.Minimal
    if (isSettingsOwnerMismatch(page, taskAccess::retains)) {
        ProfileSettingsLayout("无法继续", onBack = navigation::closeWorkspace) {
            SettingsNoticeCard(CHANGED_ROUTE_OWNER)
        }
        return
    }
    val pageAuth = state.authGeneration
    val primaryBot = profiles.directory?.defaultProfile
    val usageMode = botPreferences.activeMode
    val profileSelection =
        rememberSaveable(
            page.profile,
            page.requestedOwner,
            saver = SettingsProfileSelectionState.Saver,
        ) {
            SettingsProfileSelectionState(page.profile)
        }
    val settingsProfile = profileSelection.selectedProfile ?: primaryBot
    LaunchedEffect(
        settingsProfile,
        profiles.directoryVerified,
        networkRevision,
        settingsProfile?.let(chatConnections::get),
    ) {
        if (settingsProfile != null) {
            directoryOwner.refreshCapabilities(settingsProfile, false, false, false)
        }
    }
    val activeOriginKey = api.origin.toString()
    val localServerLabel = stringResource(R.string.parity_top_this_phone)
    val settingsServerEntries =
        buildSettingsServerEntries(
            dashboard = dashboard,
            wave2 = wave2,
            activeOriginKey = activeOriginKey,
            localServerLabel = localServerLabel,
            savedLogins = savedLogins,
        )
    val storageAccess =
        rememberSettingsStorageAccess(
            identity = identity,
            localSearch = directory.localSearch,
            workspaces = workspace.workspaces,
            pageAuth = pageAuth,
            displaySettings = displaySettings,
            themePreferences = themePreferences,
            dashboard = dashboard,
        )
    ProfileSettingsScreen(
        store = profiles,
        keepAwakeController = parity.keepAwakeController,
        keepAwakePolicyStore = parity.keepAwakePolicyStore,
        isLocalPhoneServer = api.phone != null,
        phoneControlProfile = settingsProfile,
        phoneControlSlot = { index, count ->
            SettingsPhoneControlSlot(
                settingsProfile = settingsProfile,
                profiles = profiles,
                mobileGrantStore = parity.mobileGrantStore,
                mobileCoordinator = parity.mobileCoordinator,
                dashboard = dashboard,
                loginTabs = loginTabs,
                index = index,
                count = count,
            )
        },
        botCreator = botCreator,
        creationModels = lifecycle::creationModels,
        onMessageBot = { target, managed ->
            val section =
                if (managed) {
                    ConsolidatedSettingsSection.MANAGED_PROFILE
                } else {
                    ConsolidatedSettingsSection.PROFILE
                }
            sessionNavigation.openBotDraft(
                target,
                pageAuth,
                HermesWorkspace.Settings(target, section, page.openBot),
            )
        },
        chatContract = settingsProfile?.let(chatContracts::get),
        profile = page.profile,
        preferences = botPreferences,
        onBack = { if (navigation.workspace === page) navigation.closeWorkspace() },
        openBot = page.openBot,
        initialBotField = page.requestedField,
        usageMode = usageMode,
        onUsageMode = onChangeMode,
        onOpenModule = parity::openRoute,
        onSearch = { parity.commandPaletteController.open() },
        managementPage = navigation.managementPage,
        analyticsOwner =
            settingsProfile
                ?.takeUnless { minimal }
                ?.let { wave2.analyticsOwner(it, pageAuth) },
        usage = wave2.usage,
        onUnauthorized = lifecycle::handle401,
        homeScroll = settingsHomeScroll,
        onOpenArchive =
            if (minimal) {
                null
            } else {
                {
                    navigation.fromSettings(settingsProfile, selecting = false)
                    navigation.workspace = null
                }
            },
        onSignOut = { lifecycle.endSession(pageAuth, null) },
        serverAddress =
            if (api.phone != null) {
                localServerLabel
            } else {
                api.origin
                    .toString()
                    .removeSuffix("/")
            },
        connectionStatus = connectionState.connectionStatus,
        onSwitchServer = { lifecycle.leaveWorkspace(onSwitchServer) },
        onClaimLegacy = onClaimLegacy?.let { claim -> { lifecycle.leaveWorkspace(claim) } },
        themePreferences = themePreferences,
        storage = storageAccess,
        accountInfo =
            connectionState.accountInfo
                ?: api.userId?.let { AuthAccountInfo(authenticated = true, subject = it) },
        snapshotProfile = settingsProfile,
        capabilitySnapshot = settingsProfile?.let(capabilitySnapshots::get) ?: ProfileCapabilitySnapshot(),
        onRefreshCapabilities = { selected, manual ->
            directoryOwner.refreshCapabilities(selected, true, manual, false)
        },
        onSkillsChanged = { directoryOwner.refreshCapabilities(it, true, false, true) },
        onSelectedProfileChange = profileSelection::select,
        modelCatalog = settingsProfile?.let { sprint.modelCatalogFor(it, pageAuth) },
        modelCatalogLoading = settingsProfile?.let { sprint.modelCatalogLoading[it] == true } == true,
        modelCatalogError = settingsProfile?.let(sprint.modelCatalogErrors::get),
        modelCatalogWatch =
            settingsProfile?.let {
                sprint.modelCatalogWatch(
                    it,
                    pageAuth,
                    wave2.hermesFeatures(api),
                    lifecycle::handle401,
                )
            },
        onReloadModelCatalog = { target ->
            sprint.loadModelCatalog(
                target,
                pageAuth,
                force = true,
                onUnauthorized = lifecycle::handle401,
            )
        },
        initialExpandedSection = page.initialSection,
        savedServers = settingsServerEntries,
        serverNotice = accountSwitch.serverNotice,
        serverToLogin = page.serverToLogin,
        onSelectSavedServer = accountSwitch::selectSavedServer,
        onRenameServer = { key, name ->
            val server = dashboard.servers.firstOrNull { it.originKey == key }
            server != null && dashboard.rename(server, name)
        },
        onOpenServers = { wave2.refreshStaleHealth(dashboard.servers, pageAuth) },
        onCheckServer = { key ->
            dashboard.servers.firstOrNull { it.originKey == key }?.let {
                wave2.refreshServerHealth(listOf(it), pageAuth, force = true)
            }
        },
        onDiscoverLogin = { key ->
            dashboard.servers.firstOrNull { it.originKey == key }?.let {
                wave2.probeAuthProviders(it, dashboard, pageAuth)
            }
        },
        onSignOutSaved = { key ->
            dashboard.servers
                .firstOrNull { it.originKey == key && it.originKey != activeOriginKey }
                ?.let {
                    dashboard.signOutSaved(it)
                    wave2.forgetServer(it.originKey)
                    accountSwitch.serverNotice = dashboard.error
                }
        },
        onRetryDiscovery = { originKey ->
            dashboard.servers.firstOrNull { it.originKey == originKey }?.let {
                wave2.probeAuthProviders(it, dashboard, pageAuth, force = true)
            }
        },
        onAddServer = { newServer -> saveDashboardServer(dashboard, newServer) },
        onRemoveServer = { originKey ->
            val target = dashboard.servers.firstOrNull { it.originKey == originKey }
            if (target != null) {
                dashboard.remove(target)
                wave2.forgetServer(target.originKey)
                accountSwitch.serverNotice = dashboard.error
            }
        },
        onStartNousLogin = { originKey ->
            startNousServerLogin(dashboard, wave2, loginTabs, originKey, pageAuth)
        },
        onPasswordLogin = { originKey, provider, username, password ->
            startPasswordServerLogin(dashboard, wave2, originKey, provider, username, password, pageAuth)
        },
        cloudMachines = wave2.cloudSnapshot,
        cloudDiscoveryChecked = wave2.cloudDiscoveryChecked,
        onOpenCloudMachines =
            if (api.phone != null) {
                null
            } else {
                {
                    wave2.refreshCloudMachines(
                        refresh = false,
                        authGen = pageAuth,
                        onUnauthorized = lifecycle::handle401,
                    )
                }
            },
        onRefreshCloudMachines = {
            wave2.refreshCloudMachines(
                refresh = true,
                authGen = pageAuth,
                onUnauthorized = lifecycle::handle401,
            )
        },
        onAddCloudMachineServer = { cloudServer ->
            dashboard.addServer(cloudServer)
            wave2.refreshServerHealth(listOf(cloudServer), pageAuth, force = true)
        },
        voiceOwner = accountKey,
        serverTtsSupported = ListeningServerTtsBridge.serverTtsSupportedState,
        onOpenListeningQueue = { ListeningQueue.openPanel = true },
        listeningQueueCount = ListeningQueue.items.size,
        onStartMultiSelectDelete = {
            navigation.fromSettings(settingsProfile, selecting = true)
            navigation.workspace = null
        },
        cleanupTarget = wave2.cleanupTarget(settingsProfile ?: primaryBot, pageAuth),
        onCountEmptySessions = { wave2.countEmptySessions(it, lifecycle::handle401) },
        onDeleteEmptySessions = { target, confirmed ->
            wave2
                .deleteEmptySessions(target, confirmed, lifecycle::handle401)
                .also {
                    if (it.isSuccess || (it.exceptionOrNull() as? ApiException)?.maybeAccepted == true) {
                        directoryOwner.directoryPolling.changed()
                    }
                }
        },
    )
}

@Composable
private fun SettingsPhoneControlSlot(
    settingsProfile: String?,
    profiles: BotProfileStore,
    mobileGrantStore: MobileGrantStore,
    mobileCoordinator: MobileExecutionCoordinator,
    dashboard: DashboardSessions,
    loginTabs: LoginTabs,
    index: Int,
    count: Int,
) {
    val hasStandalone = StandaloneRuntimeLaunchers.current() != null
    val totalCount = count + 1 + if (hasStandalone) 1 else 0
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        InlinePhoneControlSwitchRow(
            profile = settingsProfile,
            profileLabel =
                settingsProfile?.let { id ->
                    profiles.summaries[id]?.label?.takeIf(String::isNotBlank) ?: id
                },
            store = mobileGrantStore,
            coordinator = mobileCoordinator,
            index = index,
            count = totalCount,
            wrappedInCard = true,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            leadingIcon = HermesIcon.Pointer,
        )
        CompanionTermuxSettingsRow(
            dashboard = dashboard,
            loginTabs = loginTabs,
            index = index + 1,
            count = totalCount,
        )
        if (hasStandalone) {
            StandaloneRuntimeSettingsRow(
                dashboard = dashboard,
                index = index + 2,
                count = totalCount,
            )
        }
    }
}

private fun buildSettingsServerEntries(
    dashboard: DashboardSessions,
    wave2: Wave2WorkspaceController,
    activeOriginKey: String,
    localServerLabel: String,
    savedLogins: Set<String>?,
): List<SettingsServerEntry> =
    dashboard.phoneSettingsEntry(localServerLabel) +
        dashboard.servers.map { srv ->
            val isCurrent = srv.originKey == activeOriginKey
            SettingsServerEntry(
                originKey = srv.originKey,
                name = dashboard.label(srv) ?: srv.display.removePrefix("https://"),
                address = srv.display,
                health = wave2.serverHealthByOrigin[srv.originKey],
                isCurrent = isCurrent,
                signedIn = isCurrent || savedLogins?.contains(srv.originKey) == true,
                checkingLogin = !isCurrent && savedLogins == null,
                authProviders = wave2.authProvidersByOrigin[srv.originKey].orEmpty(),
                healthCheck = wave2.serverChecksByOrigin[srv.originKey] ?: ServerCheck(),
                discoveryPending = !isCurrent && wave2.loginChecksByOrigin[srv.originKey]?.checking == true,
                discoveryChecked = !isCurrent && srv.originKey in wave2.authProvidersByOrigin,
                loginCheck = wave2.loginChecksByOrigin[srv.originKey] ?: ServerCheck(),
                discoveryError = wave2.authDiscoveryErrors[srv.originKey],
                lastProvider = dashboard.lastProvider(srv),
            )
        }

internal fun isSettingsStorageAccessValid(
    state: ChatState,
    pageAuth: Int,
    gatewayAuth: Long,
    currentGatewayAuth: Long,
    dashboardAccount: DashboardAccount?,
    currentDashboardAccount: DashboardAccount?,
): Boolean =
    state.logged &&
        state.authGeneration == pageAuth &&
        currentGatewayAuth == gatewayAuth &&
        (dashboardAccount == null || currentDashboardAccount === dashboardAccount)

@Composable
private fun rememberSettingsStorageAccess(
    identity: AccountIdentityHandle,
    localSearch: LocalSessionSearch,
    workspaces: WorkspaceReadStores,
    pageAuth: Int,
    displaySettings: TranscriptDisplaySettings,
    themePreferences: HermesThemePreferences,
    dashboard: DashboardSessions,
): StorageAccess {
    val ctx = LocalContext.current
    val api = identity.api
    val accountKey = identity.accountKey
    val state = identity.state
    val botPreferences = identity.botPreferences
    val dashboardAccount = identity.dashboardAccount
    return remember(
        accountKey,
        botPreferences,
        displaySettings,
        localSearch,
        workspaces,
        dashboardAccount,
        api,
        state,
        pageAuth,
        api.nativeGateway.authenticationGeneration,
    ) {
        val gatewayAuth = api.nativeGateway.authenticationGeneration
        StorageAccess(
            accountKey,
            PersonalSettingsStore(
                botPreferences,
                displaySettings,
                themePreferences,
                voices = ctx.voicePreferences(accountKey),
            ),
            localSearch,
            workspaces,
            TemporaryFiles(ctx.cacheDir, ctx.filesDir),
            api.sentPhotos(),
            SettingsFileGrant(
                accountKey,
                dashboardAccount ?: api,
                pageAuth,
                gatewayAuth,
            ),
            legacyRecords =
                dashboardAccount?.let {
                    LegacyRecordsCleaner(
                        ctx.applicationContext,
                        it.storage,
                        dashboard.migration,
                    )
                },
        ) {
            isSettingsStorageAccessValid(
                state = state,
                pageAuth = pageAuth,
                gatewayAuth = gatewayAuth,
                currentGatewayAuth = api.nativeGateway.authenticationGeneration,
                dashboardAccount = dashboardAccount,
                currentDashboardAccount = dashboard.account,
            )
        }
    }
}

private fun saveDashboardServer(
    dashboard: DashboardSessions,
    newServer: DashboardServer,
): Result<Unit> =
    runCatching {
        if (newServer.isCleartextHttp) {
            dashboard.confirmPrivateServer(newServer)
        } else {
            dashboard.addServer(newServer)
        }
    }.fold(
        { Result.success(Unit) },
        { Result.failure(ApiException("无法保存服务器。请重试。")) },
    )

private suspend fun startNousServerLogin(
    dashboard: DashboardSessions,
    wave2: Wave2WorkspaceController,
    loginTabs: LoginTabs,
    originKey: String,
    pageAuth: Int,
): Result<Unit> {
    val target =
        dashboard.servers.firstOrNull { it.originKey == originKey }
            ?: return Result.failure(ApiException("未找到该服务器"))
    val err = dashboard.signInSecondaryWithNous(target, loginTabs)
    return if (err == null) {
        wave2.forgetServer(target.originKey)
        wave2.refreshServerHealth(listOf(target), pageAuth, force = true)
        Result.success(Unit)
    } else {
        Result.failure(ApiException(err))
    }
}

private suspend fun startPasswordServerLogin(
    dashboard: DashboardSessions,
    wave2: Wave2WorkspaceController,
    originKey: String,
    provider: String,
    username: String,
    password: CharArray,
    pageAuth: Int,
): Result<Unit> {
    val target = dashboard.servers.firstOrNull { it.originKey == originKey }
    if (target == null) {
        password.fill('\u0000')
        return Result.failure(ApiException("未找到该服务器"))
    }
    val err = dashboard.signInSecondaryWithPassword(target, provider, username, password)
    return if (err == null) {
        wave2.forgetServer(target.originKey)
        wave2.refreshServerHealth(listOf(target), pageAuth, force = true)
        Result.success(Unit)
    } else {
        Result.failure(ApiException(err))
    }
}
