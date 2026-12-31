package app.hermes.android

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * All-in-one first-launch features and OS permissions checklist.
 * Preserves brief unofficial attribution and optional official Play link without story or license walls.
 * Strictly separates Android OS permissions from Bot/Agent grants and never blocks entering the app.
 */
@Composable
internal fun FirstLaunchSetupDialog(
    store: OnboardingStore,
    onDismiss: () -> Unit,
    onOpenBotGrants: (() -> Unit)? = null,
    isReviewMode: Boolean = false,
    links: ProjectLinks = rememberProjectLinks(),
) {
    SelfAppControlGuard.ProtectScreen()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val onboardingState by store.state.collectAsState()
    val skippedGroupIds = onboardingState.firstLaunchSkippedGroupIds
    val stackActions = LocalDensity.current.fontScale >= 1.5f

    var refreshTick by remember { mutableIntStateOf(0) }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    var healthAvailability by remember { mutableStateOf(HealthConnectAvailability.Unavailable) }
    var healthGranted by remember { mutableStateOf<Set<String>>(emptySet()) }
    var healthLoaded by remember { mutableStateOf(false) }
    var runtimeRequestInFlight by rememberSaveable { mutableStateOf(false) }
    var healthRequestInFlight by remember { mutableStateOf(false) }
    var showHealthDetails by rememberSaveable { mutableStateOf(false) }
    var showInstallDetails by rememberSaveable { mutableStateOf(false) }
    val resumeTracker = remember { FirstLaunchResumeRefreshState() }

    val permissionCoordinator =
        rememberSystemPermissionRouter(
            watchedRequests = FirstLaunchPermissionsCatalog.specialPermissionRequests,
            onReturnOutcome = { outcome ->
                val shouldRefresh = resumeTracker.onLifecycleEvent(Lifecycle.Event.ON_RESUME, outcome)
                statusNotice = resumeTracker.lastReturnNoticeZh
                if (shouldRefresh) {
                    refreshTick++
                }
            },
        )
    val specialStatuses by permissionCoordinator.statuses.collectAsState()

    val runtimeLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            runtimeRequestInFlight = false
            context.recordMicrophoneResult(results)
            val currentGranted = readFirstLaunchRuntimePermissions(context)
            statusNotice = formatRuntimeRequestResultNoticeZh(results, currentGranted)
            refreshTick++
        }

    val healthConnectLauncher =
        rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { grantedSet ->
            healthRequestInFlight = false
            statusNotice =
                if (grantedSet.isEmpty()) {
                    "未开启健康数据权限，可前往 Health Connect 设置查看。"
                } else {
                    "健康数据权限已更新，正在刷新状态。"
                }
            refreshTick++
        }

    DisposableEffect(lifecycle, resumeTracker) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (resumeTracker.onLifecycleEvent(event)) {
                    refreshTick++
                }
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(context, refreshTick) {
        val sdkStatus =
            try {
                HealthConnectClient.getSdkStatus(context.applicationContext)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                healthAvailability = HealthConnectAvailability.Unavailable
                healthGranted = emptySet()
                healthLoaded = false
                return@LaunchedEffect
            }
        healthAvailability =
            when (sdkStatus) {
                HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.Available
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                    HealthConnectAvailability.ProviderUpdateRequired
                else -> HealthConnectAvailability.Unavailable
            }
        if (sdkStatus != HealthConnectClient.SDK_AVAILABLE) {
            healthGranted = emptySet()
            healthLoaded = true
            return@LaunchedEffect
        }
        val fetched =
            withContext(Dispatchers.IO) {
                try {
                    val client = HealthConnectClient.getOrCreate(context.applicationContext)
                    client.permissionController.getGrantedPermissions()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
        if (fetched != null) {
            healthGranted = fetched
            healthLoaded = true
        } else {
            healthLoaded = false
        }
    }

    val runtimeGranted =
        remember(context, refreshTick) {
            readFirstLaunchRuntimePermissions(context)
        }

    val snapshot =
        remember(runtimeGranted, specialStatuses, healthAvailability, healthGranted, healthLoaded, skippedGroupIds) {
            FirstLaunchPermissionSnapshot(
                runtimeGranted = runtimeGranted,
                specialStatuses = specialStatuses,
                healthAvailability = healthAvailability,
                healthGranted = healthGranted,
                healthLoaded = healthLoaded,
                skippedGroupIds = skippedGroupIds,
            )
        }

    val summary = remember(snapshot) { FirstLaunchPermissionsCatalog.summarize(snapshot) }
    val micPermission = remember(context, refreshTick) { context.microphonePermission() }
    val pendingRuntime = FirstLaunchPermissionsCatalog.pendingRuntimePermissions(snapshot)
    val batchRuntime = requestableRuntimePermissions(pendingRuntime, micPermission)
    val micSettings = Manifest.permission.RECORD_AUDIO in pendingRuntime && Manifest.permission.RECORD_AUDIO !in batchRuntime
    val pendingHealth = remember(snapshot) { FirstLaunchPermissionsCatalog.pendingHealthPermissions(snapshot) }

    val anyRequestInFlight = runtimeRequestInFlight || healthRequestInFlight

    fun launchRuntimeRequest(permissions: List<String>) {
        if (permissions.isEmpty() || runtimeRequestInFlight || healthRequestInFlight) return
        val requestable = requestableRuntimePermissions(permissions, context.microphonePermission())
        if (requestable.isEmpty()) {
            refreshTick++
            return
        }
        runtimeRequestInFlight = true
        try {
            runtimeLauncher.launch(requestable.toTypedArray())
        } catch (_: ActivityNotFoundException) {
            runtimeRequestInFlight = false
            permissionCoordinator.launch(SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS))
            statusNotice = "系统未能弹出授权窗口，已为你打开应用系统详情。"
        } catch (_: SecurityException) {
            runtimeRequestInFlight = false
            permissionCoordinator.launch(SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS))
            statusNotice = "系统拒绝弹出授权窗口，请在应用系统详情中检查。"
        } catch (_: IllegalStateException) {
            runtimeRequestInFlight = false
            permissionCoordinator.launch(SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS))
            statusNotice = "当前无法弹出授权窗口，已为你打开应用系统详情。"
        }
    }

    fun launchSpecialSettings(request: SystemPermissionRequest) {
        val result = permissionCoordinator.launch(request)
        if (result is SystemPermissionLaunchResult.Failed) {
            statusNotice = result.reason
        }
    }

    fun launchHealthAuthorization() {
        when (val action = resolveHealthLaunchAction(healthAvailability, pendingHealth)) {
            FirstLaunchHealthAction.OpenSettings ->
                launchSpecialSettings(SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS))
            is FirstLaunchHealthAction.RequestPermissions -> {
                if (runtimeRequestInFlight || healthRequestInFlight) return
                healthRequestInFlight = true
                try {
                    healthConnectLauncher.launch(action.permissions)
                } catch (_: ActivityNotFoundException) {
                    healthRequestInFlight = false
                    launchSpecialSettings(SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS))
                } catch (_: SecurityException) {
                    healthRequestInFlight = false
                    launchSpecialSettings(SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS))
                } catch (_: IllegalStateException) {
                    healthRequestInFlight = false
                    launchSpecialSettings(SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS))
                }
            }
        }
    }

    fun toggleGroupSkipped(
        groupId: String,
        currentlySkipped: Boolean,
    ) {
        val wantSkipped = !currentlySkipped
        val updated = store.setFirstLaunchGroupSkipped(groupId, wantSkipped)
        val persistedSkipped = groupId in store.state.value.firstLaunchSkippedGroupIds
        if (!updated && persistedSkipped != wantSkipped) {
            statusNotice = "当前偏好记录无法读取，暂未保存该项跳过状态。"
        }
    }

    fun skipAndClose() {
        if (!isReviewMode) {
            store.markFirstLaunchSetupSkipped(skippedGroupIds)
        }
        onDismiss()
    }

    fun completeAndClose() {
        if (!isReviewMode) {
            store.markFirstLaunchSetupCompleted(skippedGroupIds)
        }
        onDismiss()
    }

    val dims = HermesDesign.dimens
    val space = dims.spacing
    val scheme = MaterialTheme.colorScheme
    val cardShape = RoundedCornerShape(dims.radii.card)
    val sectionGap = space.md

    Dialog(
        onDismissRequest = ::skipAndClose,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = true,
                dismissOnClickOutside = false,
            ),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .displayCutoutPadding()
                    .padding(horizontal = space.md, vertical = space.md),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier =
                    Modifier
                        .widthIn(max = 560.dp)
                        .fillMaxWidth()
                        .testTag("first-launch-setup-dialog"),
                shape = RoundedCornerShape(28.dp),
                color = scheme.surfaceContainerLow,
                tonalElevation = 2.dp,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = space.lg, vertical = space.lg),
                        verticalArrangement = Arrangement.spacedBy(sectionGap),
                    ) {
                        FirstLaunchHeader(
                            summary = summary,
                            stackActions = stackActions,
                            isReviewMode = isReviewMode,
                            onSkip = ::skipAndClose,
                        )

                        FirstLaunchSeparationBanner(
                            onOpenBotGrants = onOpenBotGrants,
                        )

                        statusNotice?.let { notice ->
                            Surface(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .testTag("first-launch-status-notice"),
                                shape = RoundedCornerShape(14.dp),
                                color = scheme.secondaryContainer,
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = space.md, vertical = space.sm),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(space.sm),
                                ) {
                                    Text(
                                        text = notice,
                                        modifier =
                                            Modifier
                                                .weight(1f)
                                                .semantics { liveRegion = LiveRegionMode.Polite },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSecondaryContainer,
                                    )
                                    TextButton(onClick = { statusNotice = null }) {
                                        Text("知道了")
                                    }
                                }
                            }
                        }

                        // Section 1: 9 batchable normal runtime permissions
                        FirstLaunchSectionBlock(
                            category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                            progressLabel = "${summary.runtimeGrantedCount}/${summary.runtimeTotalCount}",
                        ) {
                            HermesButton(
                                text =
                                    if (batchRuntime.isEmpty() && micSettings) {
                                        "麦克风需在设置中开启"
                                    } else if (batchRuntime.isEmpty()) {
                                        "常用权限已处理"
                                    } else {
                                        "授权常用权限（${batchRuntime.size}）"
                                    },
                                onClick = { launchRuntimeRequest(batchRuntime) },
                                enabled = batchRuntime.isNotEmpty() && !anyRequestInFlight,
                                modifier = Modifier.fillMaxWidth().testTag("first-launch-batch-runtime"),
                                maxLines = Int.MAX_VALUE,
                                centerWrappedLabel = true,
                            )
                            FirstLaunchPermissionsCatalog.runtimeGroups.forEach { group ->
                                val groupSummary = FirstLaunchPermissionsCatalog.evaluateGroupSummary(group, snapshot)
                                val groupPending = FirstLaunchPermissionsCatalog.pendingRuntimePermissionsForGroup(group, snapshot)
                                val openMicSettings =
                                    group == FirstLaunchPermissionGroup.MICROPHONE &&
                                        requestableRuntimePermissions(groupPending, micPermission).isEmpty()
                                FirstLaunchGroupRow(
                                    summary = groupSummary,
                                    stackActions = stackActions,
                                    primaryActionLabel =
                                        when {
                                            groupSummary.grantedCount == groupSummary.totalCount -> null
                                            openMicSettings -> stringResource(R.string.dictation_open_settings)
                                            groupPending.isNotEmpty() -> "允许"
                                            else -> null
                                        },
                                    primaryActionEnabled = !anyRequestInFlight,
                                    onPrimaryAction = {
                                        if (openMicSettings) {
                                            launchSpecialSettings(SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS))
                                        } else if (groupPending.isNotEmpty()) {
                                            launchRuntimeRequest(groupPending)
                                        }
                                    },
                                    onToggleSkip = { toggleGroupSkipped(group.id, groupSummary.skipped) },
                                )
                            }
                        }

                        // Section 2: 4 special OS settings pages via SystemPermissionRouter
                        FirstLaunchSectionBlock(
                            category = FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS,
                            progressLabel = "${summary.specialGrantedCount}/${summary.specialTotalCount}",
                        ) {
                            FirstLaunchPermissionsCatalog.specialOsEntries.forEach { entry ->
                                val groupSummary = FirstLaunchPermissionsCatalog.evaluateGroupSummary(entry.group, snapshot)
                                val destination = entry.specialDestination
                                val request =
                                    destination?.let {
                                        SystemPermissionRequest(destination = it, rationaleZh = entry.purposeZh)
                                    }
                                FirstLaunchGroupRow(
                                    summary = groupSummary,
                                    stackActions = stackActions,
                                    primaryActionLabel =
                                        if (groupSummary.grantedCount == groupSummary.totalCount) {
                                            null
                                        } else {
                                            "去开启"
                                        },
                                    onPrimaryAction = {
                                        if (request != null) launchSpecialSettings(request)
                                    },
                                    onToggleSkip = { toggleGroupSkipped(entry.group.id, groupSummary.skipped) },
                                )
                            }
                        }

                        // Section 3: 31 Health Connect permissions
                        FirstLaunchSectionBlock(
                            category = FirstLaunchPermissionCategory.HEALTH_CONNECT,
                            progressLabel = "${summary.healthGrantedCount}/${summary.healthTotalCount}",
                        ) {
                            val healthActionLabel =
                                when {
                                    healthAvailability != HealthConnectAvailability.Available -> "查看 Health Connect"
                                    pendingHealth.isEmpty() -> "管理健康权限"
                                    else -> "授权健康数据（${pendingHealth.size}）"
                                }
                            HermesButton(
                                text = healthActionLabel,
                                onClick = ::launchHealthAuthorization,
                                enabled =
                                    healthAvailability != HealthConnectAvailability.Available ||
                                        pendingHealth.isEmpty() ||
                                        !anyRequestInFlight,
                                style = HermesButtonStyle.Tonal,
                                modifier = Modifier.fillMaxWidth().testTag("first-launch-health-action"),
                                maxLines = Int.MAX_VALUE,
                                centerWrappedLabel = true,
                            )
                            FirstLaunchPermissionsCatalog.healthGroups.forEach { group ->
                                val groupSummary = FirstLaunchPermissionsCatalog.evaluateGroupSummary(group, snapshot)
                                FirstLaunchGroupRow(
                                    summary = groupSummary,
                                    stackActions = stackActions,
                                    primaryActionLabel = null,
                                    onPrimaryAction = {},
                                    onToggleSkip = { toggleGroupSkipped(group.id, groupSummary.skipped) },
                                )
                            }
                            FirstLaunchExpandableDetails(
                                label =
                                    if (showHealthDetails) {
                                        "收起健康权限明细"
                                    } else {
                                        "查看 ${FirstLaunchPermissionsCatalog.healthConnectEntries.size} 项健康权限"
                                    },
                                expanded = showHealthDetails,
                                onToggle = { showHealthDetails = !showHealthDetails },
                            ) {
                                FirstLaunchPermissionsCatalog.healthConnectEntries.forEach { entry ->
                                    val status = FirstLaunchPermissionsCatalog.evaluateEntryStatus(entry, snapshot)
                                    FirstLaunchDetailLine(entry.labelZh, status.labelZh)
                                }
                            }
                        }

                        // Section 4: 9 install-time permissions
                        FirstLaunchSectionBlock(
                            category = FirstLaunchPermissionCategory.INSTALL_TIME,
                            progressLabel = "${summary.installTimeCount} 项",
                        ) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = cardShape,
                                color = scheme.surfaceContainer,
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = space.md, vertical = space.sm),
                                    verticalArrangement = Arrangement.spacedBy(space.xs),
                                ) {
                                    Text(
                                        text = "联网、网络状态、系统闹钟、开机恢复、唤醒、前台运行与音频设备切换共 9 项基础权限随安装自动具备，无需逐项开启。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = FIRST_LAUNCH_RELEASE_UPDATE_NOTE,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                    )
                                }
                            }
                            FirstLaunchExpandableDetails(
                                label =
                                    if (showInstallDetails) {
                                        "收起安装自带明细"
                                    } else {
                                        "查看 ${FirstLaunchPermissionsCatalog.installTimeEntries.size} 项明细"
                                    },
                                expanded = showInstallDetails,
                                onToggle = { showInstallDetails = !showInstallDetails },
                            ) {
                                FirstLaunchPermissionsCatalog.installTimeEntries.forEach { entry ->
                                    FirstLaunchDetailLine(entry.labelZh, entry.purposeZh)
                                }
                            }
                        }

                        // Brief upstream attribution & user-opened official Play link (no story / license wall).
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = cardShape,
                            color = scheme.surfaceContainer,
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = space.md, vertical = space.sm),
                                verticalArrangement = Arrangement.spacedBy(space.xs),
                            ) {
                                Text(
                                    text = hermesString(AppStringKey.START_CREDIT),
                                    modifier = Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = scheme.onSurface,
                                )
                                Text(
                                    text = hermesString(AppStringKey.START_OFFICIAL),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                                OfficialMobileLink(links)
                            }
                        }
                    }

                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
                    FirstLaunchFooter(
                        stackActions = stackActions,
                        isReviewMode = isReviewMode,
                        onSkip = ::skipAndClose,
                        onComplete = ::completeAndClose,
                    )
                }
            }
        }
    }
}

@Composable
private fun FirstLaunchHeader(
    summary: FirstLaunchProgressSummary,
    stackActions: Boolean,
    isReviewMode: Boolean,
    onSkip: () -> Unit,
) {
    val space = HermesDesign.dimens.spacing
    val scheme = MaterialTheme.colorScheme
    val titleBlock: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(space.xxs)) {
            Text(
                text = "功能与系统权限",
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
            Text(
                text = hermesString(AppStringKey.START_UNOFFICIAL),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
    }
    if (stackActions) {
        Column(verticalArrangement = Arrangement.spacedBy(space.xs)) {
            titleBlock(Modifier.fillMaxWidth())
            TextButton(
                onClick = onSkip,
                modifier = Modifier.testTag("first-launch-header-skip"),
            ) {
                Text(if (isReviewMode) "关闭" else "跳过")
            }
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(space.sm),
        ) {
            titleBlock(Modifier.weight(1f))
            TextButton(
                onClick = onSkip,
                modifier = Modifier.testTag("first-launch-header-skip"),
            ) {
                Text(if (isReviewMode) "关闭" else "跳过")
            }
        }
    }
    val overview =
        "共 ${summary.totalEntries} 项 · 常用 ${summary.runtimeGrantedCount}/${summary.runtimeTotalCount}" +
            " · 系统专属 ${summary.specialGrantedCount}/${summary.specialTotalCount}" +
            " · 健康 ${summary.healthGrantedCount}/${summary.healthTotalCount}" +
            " · 安装自带 ${summary.installTimeCount}"
    Text(
        text = overview,
        modifier = Modifier.fillMaxWidth().testTag("first-launch-summary-line"),
        style = MaterialTheme.typography.labelMedium,
        color = scheme.primary,
    )
}

@Composable
private fun FirstLaunchSeparationBanner(onOpenBotGrants: (() -> Unit)?) {
    val dims = HermesDesign.dimens
    val space = dims.spacing
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("first-launch-bot-grant-separation"),
        shape = RoundedCornerShape(dims.radii.card),
        color = scheme.primaryContainer.copy(alpha = 0.45f),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = space.md, vertical = space.sm),
            verticalArrangement = Arrangement.spacedBy(space.xs),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(space.sm),
            ) {
                HermesIconGlyph(
                    HermesIcon.Shield,
                    contentDescription = null,
                    size = dims.sizes.iconMedium,
                    tint = scheme.primary,
                )
                Text(
                    text = FIRST_LAUNCH_OS_VS_BOT_GRANT_NOTICE,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurface,
                )
            }
            if (onOpenBotGrants != null) {
                TextButton(onClick = onOpenBotGrants) {
                    Text("去管理 Bot 授权")
                }
            }
        }
    }
}

@Composable
private fun FirstLaunchSectionBlock(
    category: FirstLaunchPermissionCategory,
    progressLabel: String,
    content: @Composable () -> Unit,
) {
    val space = HermesDesign.dimens.spacing
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(space.sm),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(space.sm),
        ) {
            Text(
                text = category.titleZh,
                modifier = Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleSmall,
                color = scheme.primary,
            )
            Text(
                text = progressLabel,
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
            )
        }
        Text(
            text = category.summaryZh,
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
        content()
    }
}

@Composable
private fun FirstLaunchGroupRow(
    summary: FirstLaunchGroupSummary,
    stackActions: Boolean,
    primaryActionLabel: String?,
    onPrimaryAction: () -> Unit,
    onToggleSkip: () -> Unit,
    primaryActionEnabled: Boolean = true,
) {
    val dims = HermesDesign.dimens
    val space = dims.spacing
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val allGranted = summary.grantedCount == summary.totalCount && !summary.unavailable
    val badgeBg =
        when {
            allGranted -> scheme.primaryContainer
            summary.skipped -> scheme.surfaceContainerHighest
            summary.unavailable -> scheme.errorContainer.copy(alpha = 0.7f)
            else -> scheme.surfaceContainerHigh
        }
    val badgeInk =
        when {
            allGranted -> scheme.onPrimaryContainer
            summary.unavailable -> scheme.onErrorContainer
            else -> scheme.onSurfaceVariant
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainer, shape)
                .border(1.dp, scheme.outlineVariant.copy(alpha = 0.35f), shape)
                .padding(horizontal = space.md, vertical = space.sm)
                .testTag("first-launch-group-${summary.group.id}"),
        verticalArrangement = Arrangement.spacedBy(space.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(space.sm),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = summary.group.titleZh,
                    style = MaterialTheme.typography.titleSmall,
                    color = scheme.onSurface,
                )
                Text(
                    text = summary.group.descriptionZh,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
            Box(
                modifier =
                    Modifier
                        .background(badgeBg, RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    text = summary.statusTextZh,
                    style = MaterialTheme.typography.labelSmall,
                    color = badgeInk,
                )
            }
        }
        val showSkipButton = !allGranted
        if (primaryActionLabel != null || showSkipButton) {
            if (stackActions) {
                Column(verticalArrangement = Arrangement.spacedBy(space.xxs)) {
                    if (primaryActionLabel != null) {
                        TextButton(onClick = onPrimaryAction, enabled = primaryActionEnabled) {
                            Text(primaryActionLabel)
                        }
                    }
                    if (showSkipButton) {
                        TextButton(onClick = onToggleSkip) {
                            Text(if (summary.skipped) "恢复此项" else "跳过")
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showSkipButton) {
                        TextButton(onClick = onToggleSkip) {
                            Text(if (summary.skipped) "恢复此项" else "跳过")
                        }
                    }
                    if (primaryActionLabel != null) {
                        TextButton(onClick = onPrimaryAction, enabled = primaryActionEnabled) {
                            Text(primaryActionLabel)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FirstLaunchExpandableDetails(
    label: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    val dims = HermesDesign.dimens
    val space = dims.spacing
    val scheme = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = dims.sizes.minTouchTarget)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button, onClick = onToggle)
                    .padding(horizontal = space.xs, vertical = space.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(space.xs),
        ) {
            Text(
                text = label,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = scheme.primary,
            )
            HermesIconGlyph(
                if (expanded) HermesIcon.ChevronDown else HermesIcon.ChevronRight,
                contentDescription = null,
                size = dims.sizes.iconMedium,
                tint = scheme.primary,
            )
        }
        if (expanded) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(start = space.xs, end = space.xs, bottom = space.xs),
                verticalArrangement = Arrangement.spacedBy(space.xxs),
            ) {
                content()
            }
        }
    }
}

@Composable
private fun FirstLaunchDetailLine(
    label: String,
    detail: String,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurface,
        )
        Text(
            text = detail,
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FirstLaunchFooter(
    stackActions: Boolean,
    isReviewMode: Boolean,
    onSkip: () -> Unit,
    onComplete: () -> Unit,
) {
    val space = HermesDesign.dimens.spacing
    val skipText = if (isReviewMode) "关闭" else "先跳过，直接进入"
    val completeText = if (isReviewMode) "完成" else "完成并进入"
    if (stackActions) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = space.lg, vertical = space.md),
            verticalArrangement = Arrangement.spacedBy(space.xs),
        ) {
            HermesButton(
                text = completeText,
                onClick = onComplete,
                modifier = Modifier.fillMaxWidth().testTag("first-launch-complete"),
                maxLines = Int.MAX_VALUE,
                centerWrappedLabel = true,
            )
            HermesButton(
                text = skipText,
                onClick = onSkip,
                style = HermesButtonStyle.Text,
                modifier = Modifier.fillMaxWidth().testTag("first-launch-skip"),
                maxLines = Int.MAX_VALUE,
                centerWrappedLabel = true,
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = space.lg, vertical = space.md),
            horizontalArrangement = Arrangement.spacedBy(space.sm, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HermesButton(
                text = skipText,
                onClick = onSkip,
                style = HermesButtonStyle.Text,
                modifier = Modifier.testTag("first-launch-skip"),
                maxLines = 2,
            )
            HermesButton(
                text = completeText,
                onClick = onComplete,
                modifier = Modifier.testTag("first-launch-complete"),
                maxLines = 2,
            )
        }
    }
}

private fun readFirstLaunchRuntimePermissions(context: Context): Map<String, Boolean> =
    FirstLaunchPermissionsCatalog.allBatchableRuntimePermissions.associateWith { permission ->
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
