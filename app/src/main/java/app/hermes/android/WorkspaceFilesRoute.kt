package app.hermes.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Bind this route once. A profile, grant or picker changing in-place cannot move a
 * pending write to a new directory, account, Bot or conversation. */
@Composable
internal fun WorkspaceFilesRoute(
    api: Api,
    owner: TaskOwner?,
    session: SessionState,
    access: TaskAccess,
    sprint: SprintWorkspaceController,
    tracker: ArtifactDiscoveryTracker?,
    profileLabel: String,
    serverLabel: String,
    initialPath: String?,
    focus: RouteFocus.File?,
    back: WorkspaceFileBack,
    onInsertDraft: (String) -> Boolean,
    onBack: () -> Unit,
) {
    if (owner == null || tracker == null || !access.retains(owner)) {
        ProfileSettingsLayout("文件", onBack) { SettingsNoticeCard(FILE_SOURCE_CHANGED) }
        return
    }
    val context = LocalContext.current
    val latestResources by rememberUpdatedState(LocalResources.current)
    val scope = rememberCoroutineScope()
    val originalApi = remember { api }
    val services = remember { api.services }
    val source =
        remember {
            focus?.artifact?.scope ?: access
                .locate(session)
                ?.takeIf {
                    it.owner == owner &&
                        session.hostedRoomKey == null &&
                        !session.directoryLegacy &&
                        !session.placeholderSid &&
                        !session.showingPreview
                }?.let { target ->
                    (target.historySessionId ?: target.sessionId)?.let(owner::artifactScope)?.takeIf { it.valid }
                }
        }
    val editor = remember { access.locate(session) }
    val sameSession by rememberUpdatedState(session)
    val retained =
        remember {
            val permits = access.captureDirectoryPermission(owner, setOfNotNull(source?.sessionId))
            val sessionGrant = source?.let { sprint.captureDeliveryAccess(owner.profile, it.sessionId) }
            val check: DeliveryPermission = {
                permits() &&
                    sessionGrant?.invoke() != false &&
                    focus?.library?.current?.invoke() != false &&
                    api === originalApi &&
                    owner.matches(originalApi) &&
                    api.services === services &&
                    (source == null || source.valid && source.ownedBy(owner))
            }
            check
        }
    val exit by rememberUpdatedState(onBack)
    val insert by rememberUpdatedState(onInsertDraft)
    val controller =
        remember {
            if (!isAllowedWorkspaceOrigin(api.origin) || !retained()) return@remember null
            val client =
                WorkspaceFileClient(
                    api.origin,
                    api.authenticatedHttpClient,
                    serverLabel,
                    services,
                    retained,
                    resources = { latestResources },
                )
            val reports = ReportLedger(context.accountPreferences("library_reports", owner.account))
            val routeEpoch = { if (services.instancePath == ServicePath.LOOPBACK) 0L else services.routeEpoch }
            WorkspaceFileController(
                scope,
                owner,
                profileLabel,
                serverLabel,
                source,
                tracker,
                WorkspaceFileOperations(
                    client,
                    owner,
                    serverLabel,
                    reports,
                    focus?.library,
                    routeEpoch = routeEpoch,
                    nowMs = services.elapsed,
                ) { profile, sid, row, guard ->
                    sprint.sessionControl.expandMessage(profile, sid, row, inlineImages = false, beforeSend = guard)
                },
                retained,
                epoch = routeEpoch,
                external = { openExternalUrlWithCustomTabs(context, it) },
                insertDraft = { insert(it) },
                leave = { exit() },
                start = initialPath,
                canInsert = {
                    editor != null &&
                        editor.owner == owner &&
                        access.resolve(editor) === sameSession &&
                        sameSession.hostedRoomKey == null &&
                        !sameSession.directoryLegacy &&
                        !sameSession.directoryViewOnly &&
                        !sameSession.showingPreview &&
                        !sameSession.previewUnavailable &&
                        !sameSession.stale &&
                        (source == null || source.sessionId == (editor.historySessionId ?: editor.sessionId))
                },
                resources = { latestResources },
            )
        }
    if (controller == null || api !== originalApi || !controller.current()) {
        ProfileSettingsLayout("文件", onBack) { SettingsNoticeCard(FILE_SOURCE_CHANGED) }
        return
    }
    DisposableEffect(controller, back) {
        back.dispatch = controller::back
        onDispose {
            back.dispatch = null
            controller.dispose()
        }
    }
    LaunchedEffect(controller) { controller.start(focus) }

    // A stale Activity result has no upload ticket after recreation. The application never
    // persists the returned URI, nor passes a path to a Bot automatically.
    var picking by remember { mutableStateOf<SelectedWorkspaceUpload?>(null) }
    val upload =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val ticket = picking
            picking = null
            val picked = uri?.let(context::workspaceUploadSource)
            controller.uploadResult(ticket, picked, if (uri != null && picked == null) "无法读取此文件。请重新选择。" else null)
        }
    val target =
        rememberDeliveryTarget(
            owner = taskKey("workspace", owner.account, owner.server, owner.profile, source?.sessionId),
            allowed = controller::current,
            capture = controller::captureCopy,
            onSaved = { controller.savedCopy = it },
            onJob = { job ->
                controller.transfer = job
                controller.transferProgress = if (job == null) null else "正在核对文件"
            },
            onMessage = { controller.feedback = it },
        )
    val network by remember(services) { services.watchNetwork(context) }
        .collectAsStateWithLifecycle(services.network)
    WorkspaceFileBrowserScreen(
        controller,
        connectivity = if (services.instancePath == ServicePath.LOOPBACK) null else network.accessIssue,
        onPick = {
            if (picking == null) {
                val ticket = controller.beginUpload()
                if (ticket != null) {
                    picking = ticket
                    safeLaunchActivityContract(
                        onLaunch = { upload.launch(arrayOf("*/*")) },
                        onUnavailable = {
                            picking = null
                            controller.uploadResult(ticket, null, "无法打开系统文件选择器。")
                        },
                    )
                }
            }
        },
        onCopy = { original, downloads ->
            val file = original.file
            if (controller.document === original && !original.dirty && controller.current(file.artifact)) {
                target(file.entry.name, file.mime, downloads) { key, permission ->
                    var last = ""
                    var next = 0L
                    controller.prepareCopy(original, context.cacheDir, key, permission) { phase, count ->
                        if (last != phase || count >= next || count == file.size) {
                            last = phase
                            next = count + 256 * 1024L
                            if (permission()) {
                                controller.transferProgress =
                                    "$phase · ${formatArtifactSize(count)} / ${formatArtifactSize(file.size)}"
                            }
                        }
                    }
                }
            }
        },
    )
}
