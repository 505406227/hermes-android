package app.hermes.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

internal fun matchesWorkspacePreviewProvenance(
    routePreviewScopeKey: String?,
    activeDialogScopeKey: String,
    sessionBotProfile: String?,
    ownerProfile: String,
    localDraftProvenance: WebPreviewProvenance?,
): Boolean =
    !routePreviewScopeKey.isNullOrBlank() &&
        sessionBotProfile == ownerProfile &&
        routePreviewScopeKey == activeDialogScopeKey &&
        localDraftProvenance != null &&
        hasCompletePreviewScope(localDraftProvenance) &&
        localDraftProvenance.sessionScopeKey == routePreviewScopeKey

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
    val webPreviewHost = LocalWebPreviewHost.current
    val localDraftProvenance = LocalWebDraft.current?.provenance
    val latestLocalDraftProvenance by rememberUpdatedState(localDraftProvenance)
    val previewSessionId =
        remember {
            source?.sessionId
                ?: editor?.takeIf { it.owner == owner }?.let { session.previewSession(owner.profile) }
        }
    val activeDoc = controller.document
    val activeDirPath =
        if (activeDoc == null && !controller.artifacts && !controller.reviewing) {
            controller.folder.listing?.path
        } else {
            null
        }
    val isOnDevice = api.phone != null
    val candidateLocalPath =
        when {
            !isOnDevice -> null
            activeDoc != null ->
                if (activeDoc.file.entry.direct && !activeDoc.dirty) activeDoc.file.resolvedPath else null
            else -> activeDirPath
        }
    val localHtmlResolution by
        produceState<Pair<String, WorkspaceHtmlEntry>?>(
            initialValue = null,
            candidateLocalPath,
        ) {
            value = null
            val targetPath = candidateLocalPath ?: return@produceState
            val resolved = withContext(Dispatchers.IO) { resolveWorkspaceHtmlEntry(targetPath) }
            value = resolved?.let { targetPath to it }
        }
    val localHtmlEntry = localHtmlResolution?.takeIf { it.first == candidateLocalPath }?.second
    val inlineHtmlSource =
        if (isOnDevice) {
            null
        } else {
            activeDoc
                ?.takeIf { doc ->
                    doc.file.entry.direct &&
                        !doc.dirty &&
                        doc.file.size <= MAX_WORKSPACE_TEXT_EDIT_BYTES.toLong() &&
                        isHtmlPreviewPath(doc.file.path) &&
                        isHtmlPreviewPath(doc.file.resolvedPath)
                }?.source
                ?.takeIf { it.editable && it.text.isNotBlank() }
        }
    val routePreviewScopeKey =
        previewSessionId?.let { sid ->
            WebPreviewProvenance(owner.server, owner.account, owner.profile, sid).sessionScopeKey
        }
    val activeDialogScopeKey =
        WebPreviewProvenance(
            owner.server,
            owner.account,
            owner.profile,
            sameSession.previewSession(owner.profile),
        ).sessionScopeKey
    val matchesActiveWorkspace =
        matchesWorkspacePreviewProvenance(
            routePreviewScopeKey = routePreviewScopeKey,
            activeDialogScopeKey = activeDialogScopeKey,
            sessionBotProfile = sameSession.botProfile,
            ownerProfile = owner.profile,
            localDraftProvenance = localDraftProvenance,
        )
    var openingWebPreview by remember { mutableStateOf(false) }
    val showWebPreviewBar =
        webPreviewHost != null &&
            matchesActiveWorkspace &&
            !openingWebPreview &&
            controller.prompt == null &&
            !controller.busy &&
            controller.current(activeDoc?.file?.artifact) &&
            (localHtmlEntry != null || inlineHtmlSource != null)
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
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
        if (showWebPreviewBar) {
            val host = checkNotNull(webPreviewHost)
            val boundSessionId = checkNotNull(previewSessionId)
            val previewLabel =
                activeDoc?.file?.entry?.name
                    ?: localHtmlEntry?.label
                    ?: "网页预览"
            HorizontalDivider()
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .hermesTonalSurface(HermesSurfaceLevel.High, RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        previewLabel,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (localHtmlEntry != null) "本地网页项目可预览" else "HTML 内容可安全预览（禁用脚本）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                HermesButton(
                    text = "多标签预览",
                    onClick = {
                        val doc = controller.document
                        val resolution = localHtmlResolution
                        val currentCandidate = candidateLocalPath
                        if (openingWebPreview || doc !== activeDoc || !controller.current(doc?.file?.artifact)) {
                            return@HermesButton
                        }
                        if (!matchesActiveWorkspace) return@HermesButton
                        if (resolution != null && currentCandidate != null && resolution.first == currentCandidate) {
                            val currentPath = doc?.file?.resolvedPath ?: controller.folder.listing?.path
                            if (currentPath != currentCandidate) return@HermesButton
                            openingWebPreview = true
                            scope.launch {
                                val mountedRef = AtomicReference<LocalProjectMount?>(null)
                                var handedOff = false
                                try {
                                    val freshEntry =
                                        withContext(Dispatchers.IO) {
                                            val verifiedEntry =
                                                resolveWorkspaceHtmlEntry(currentCandidate)
                                                    ?: throw IllegalArgumentException("Entry unavailable")
                                            val mount =
                                                host.localOrigin.mount(
                                                    verifiedEntry.rootDir,
                                                    verifiedEntry.entryRelativePath,
                                                )
                                            mountedRef.set(mount)
                                            verifiedEntry
                                        }
                                    val mounted = checkNotNull(mountedRef.get())
                                    val latestDoc = controller.document
                                    val latestPath = latestDoc?.file?.resolvedPath ?: controller.folder.listing?.path
                                    val stillValid =
                                        latestDoc === doc &&
                                            (latestDoc != null || (!controller.artifacts && !controller.reviewing)) &&
                                            latestPath == currentCandidate &&
                                            controller.current(latestDoc?.file?.artifact) &&
                                            matchesWorkspacePreviewProvenance(
                                                routePreviewScopeKey = routePreviewScopeKey,
                                                activeDialogScopeKey =
                                                    WebPreviewProvenance(
                                                        owner.server,
                                                        owner.account,
                                                        owner.profile,
                                                        sameSession.previewSession(owner.profile),
                                                    ).sessionScopeKey,
                                                sessionBotProfile = sameSession.botProfile,
                                                ownerProfile = owner.profile,
                                                localDraftProvenance = latestLocalDraftProvenance,
                                            )
                                    if (!stillValid) return@launch
                                    val label = latestDoc?.file?.entry?.name ?: freshEntry.label
                                    val prov =
                                        WebPreviewProvenance(
                                            serverId = owner.server,
                                            accountKey = owner.account,
                                            botProfile = owner.profile,
                                            sessionId = boundSessionId,
                                            sourceLabel = label,
                                            sourcePath = latestDoc?.file?.resolvedPath ?: freshEntry.rootDir.path,
                                        )
                                    host.openLocalProject(
                                        rootDir = freshEntry.rootDir,
                                        entryRelativePath = freshEntry.entryRelativePath,
                                        provenance = prov,
                                        label = label,
                                        preMounted = mounted,
                                    )
                                    handedOff = true
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: IllegalArgumentException) {
                                    controller.feedback = "无法打开本地网页预览。请确认文件仍在原处且符合安全策略。"
                                } catch (_: IOException) {
                                    controller.feedback = "无法打开本地网页预览。请稍后重试。"
                                } finally {
                                    if (!handedOff) {
                                        mountedRef.get()?.let { host.localOrigin.unmount(it.mountId) }
                                    }
                                    openingWebPreview = false
                                }
                            }
                        } else if (doc != null && inlineHtmlSource != null) {
                            val prov =
                                WebPreviewProvenance(
                                    serverId = owner.server,
                                    accountKey = owner.account,
                                    botProfile = owner.profile,
                                    sessionId = boundSessionId,
                                    sourceLabel = doc.file.entry.name,
                                    sourcePath = doc.file.resolvedPath,
                                )
                            val docId =
                                "ws:${
                                    phoneTextDigest(
                                        taskKey(owner.server, owner.account, owner.profile, boundSessionId, doc.file.resolvedPath),
                                    )
                                }"
                            host.openInlineHtml(
                                documentId = docId,
                                source = inlineHtmlSource.text,
                                provenance = prov,
                                label = doc.file.entry.name,
                                scripts = false,
                            )
                        }
                    },
                    modifier = Modifier.testTag("workspace-open-web-preview"),
                    style = HermesButtonStyle.Primary,
                    leadingIcon = AppIconName.Browser,
                )
            }
        }
    }
}
