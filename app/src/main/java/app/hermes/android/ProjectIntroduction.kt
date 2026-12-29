package app.hermes.android

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.hermesEnter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Installation-wide acknowledgement and first-install permission queue persistence.
 * Neither account switch, reset, nor replaying contextual help re-triggers it.
 */
internal class ProjectIntroduction(
    private val prefs: SharedPreferences,
    upgraded: Boolean,
) {
    var pending by mutableStateOf(!upgraded && !prefs.getBoolean(KEY_CONTINUED, false))
        private set

    var permissionsSetupDone by mutableStateOf(
        upgraded ||
            prefs.getBoolean(KEY_CONTINUED, false) ||
            prefs.getBoolean(KEY_PERMISSIONS_SETUP_DONE, false),
    )
        private set

    var permissionsSkipped by mutableStateOf(prefs.getBoolean(KEY_PERMISSIONS_SETUP_SKIPPED, false))
        private set

    var selectedCapabilityIds by mutableStateOf(
        prefs.getStringSet(KEY_SELECTED_CAPABILITIES, null)?.toSet().orEmpty(),
    )
        private set

    var attemptedPermissionIds by mutableStateOf(
        prefs.getStringSet(KEY_ATTEMPTED_PERMISSIONS, null)?.toSet().orEmpty(),
    )
        private set

    var queueActive by mutableStateOf(
        !upgraded &&
            !prefs.getBoolean(KEY_CONTINUED, false) &&
            !prefs.getBoolean(KEY_PERMISSIONS_SETUP_DONE, false) &&
            prefs.getBoolean(KEY_QUEUE_ACTIVE, false),
    )
        private set

    var persistedQueueState by mutableStateOf(
        if (queueActive) {
            FirstLaunchPersistedQueueState(
                active = true,
                currentStepKind = prefs.getString(KEY_QUEUE_CURRENT_STEP_KIND, null),
                currentStepId = prefs.getString(KEY_QUEUE_CURRENT_STEP_ID, null),
                currentStepMemberIds = prefs.getStringSet(KEY_QUEUE_CURRENT_STEP_PERMS, null)?.toSet().orEmpty(),
            )
        } else {
            FirstLaunchPersistedQueueState()
        },
    )
        private set

    fun finish() {
        val hadActiveQueue = queueActive || prefs.contains(KEY_QUEUE_ACTIVE)
        queueActive = false
        persistedQueueState = FirstLaunchPersistedQueueState()
        if (!pending && !hadActiveQueue) return
        pending = false
        prefs.edit {
            putBoolean(KEY_CONTINUED, true)
            if (hadActiveQueue) {
                remove(KEY_QUEUE_ACTIVE)
                remove(KEY_QUEUE_CURRENT_STEP_KIND)
                remove(KEY_QUEUE_CURRENT_STEP_ID)
                remove(KEY_QUEUE_CURRENT_STEP_PERMS)
            }
        }
    }

    fun saveAttemptedPermissionIds(ids: Set<String>) {
        if (ids.isEmpty()) return
        val merged = attemptedPermissionIds + ids
        if (merged == attemptedPermissionIds) return
        attemptedPermissionIds = merged
        prefs.edit {
            putStringSet(KEY_ATTEMPTED_PERMISSIONS, merged.toCollection(HashSet()))
        }
    }

    fun saveActiveQueueState(
        selectedIds: Set<String>,
        stepState: FirstLaunchPersistedQueueState,
        attemptedIds: Set<String>,
    ) {
        if (!pending || permissionsSetupDone) return
        val cleanSelected = selectedIds.filterTo(linkedSetOf(), String::isNotBlank)
        val mergedAttempted = attemptedPermissionIds + attemptedIds
        val cleanMembers = stepState.currentStepMemberIds.filterTo(linkedSetOf(), String::isNotBlank)
        val normalized =
            stepState.copy(
                active = true,
                currentStepMemberIds = cleanMembers,
            )
        queueActive = true
        persistedQueueState = normalized
        selectedCapabilityIds = cleanSelected
        attemptedPermissionIds = mergedAttempted
        prefs.edit {
            putBoolean(KEY_QUEUE_ACTIVE, true)
            if (normalized.currentStepKind.isNullOrBlank()) {
                remove(KEY_QUEUE_CURRENT_STEP_KIND)
            } else {
                putString(KEY_QUEUE_CURRENT_STEP_KIND, normalized.currentStepKind)
            }
            if (normalized.currentStepId.isNullOrBlank()) {
                remove(KEY_QUEUE_CURRENT_STEP_ID)
            } else {
                putString(KEY_QUEUE_CURRENT_STEP_ID, normalized.currentStepId)
            }
            putStringSet(KEY_QUEUE_CURRENT_STEP_PERMS, cleanMembers.toCollection(HashSet()))
            putStringSet(KEY_SELECTED_CAPABILITIES, cleanSelected.toCollection(HashSet()))
            putStringSet(KEY_ATTEMPTED_PERMISSIONS, mergedAttempted.toCollection(HashSet()))
        }
    }

    fun clearActiveQueueState() {
        val hadActive =
            queueActive ||
                prefs.contains(KEY_QUEUE_ACTIVE) ||
                prefs.contains(KEY_QUEUE_CURRENT_STEP_KIND) ||
                prefs.contains(KEY_QUEUE_CURRENT_STEP_ID) ||
                prefs.contains(KEY_QUEUE_CURRENT_STEP_PERMS)
        queueActive = false
        persistedQueueState = FirstLaunchPersistedQueueState()
        if (!hadActive) return
        prefs.edit {
            remove(KEY_QUEUE_ACTIVE)
            remove(KEY_QUEUE_CURRENT_STEP_KIND)
            remove(KEY_QUEUE_CURRENT_STEP_ID)
            remove(KEY_QUEUE_CURRENT_STEP_PERMS)
        }
    }

    fun completePermissionsSetup(
        selectedIds: Set<String>,
        attemptedIds: Set<String>,
        skipped: Boolean,
    ) {
        val mergedAttempted = attemptedPermissionIds + attemptedIds
        val cleanSelected = selectedIds.filterTo(linkedSetOf(), String::isNotBlank)
        permissionsSetupDone = true
        permissionsSkipped = skipped
        queueActive = false
        persistedQueueState = FirstLaunchPersistedQueueState()
        selectedCapabilityIds = cleanSelected
        attemptedPermissionIds = mergedAttempted
        prefs.edit {
            putBoolean(KEY_PERMISSIONS_SETUP_DONE, true)
            putBoolean(KEY_PERMISSIONS_SETUP_SKIPPED, skipped)
            putStringSet(KEY_SELECTED_CAPABILITIES, cleanSelected.toCollection(HashSet()))
            putStringSet(KEY_ATTEMPTED_PERMISSIONS, mergedAttempted.toCollection(HashSet()))
            remove(KEY_QUEUE_ACTIVE)
            remove(KEY_QUEUE_CURRENT_STEP_KIND)
            remove(KEY_QUEUE_CURRENT_STEP_ID)
            remove(KEY_QUEUE_CURRENT_STEP_PERMS)
        }
    }

    companion object {
        internal const val PREFS_NAME = "project_introduction"
        internal const val KEY_CONTINUED = "continued"
        internal const val KEY_PERMISSIONS_SETUP_DONE = "permissions_setup_done"
        internal const val KEY_PERMISSIONS_SETUP_SKIPPED = "permissions_setup_skipped"
        internal const val KEY_SELECTED_CAPABILITIES = "selected_capability_ids"
        internal const val KEY_ATTEMPTED_PERMISSIONS = "attempted_permission_ids"
        internal const val KEY_QUEUE_ACTIVE = "queue_active"
        internal const val KEY_QUEUE_CURRENT_STEP_KIND = "queue_current_step_kind"
        internal const val KEY_QUEUE_CURRENT_STEP_ID = "queue_current_step_id"
        internal const val KEY_QUEUE_CURRENT_STEP_PERMS = "queue_current_step_perms"
    }
}

internal interface FirstLaunchPermissionHarness {
    fun readSnapshot(
        context: Context,
        capabilities: List<FirstLaunchSelectableCapability>,
    ): FirstLaunchPermissionSnapshot

    fun launchRuntimeBatch(
        permissions: List<String>,
        onResult: (Map<String, Boolean>) -> Unit,
    )

    fun launchHealthConnect(
        permissions: Set<String>,
        onResult: (Set<String>) -> Unit,
    )

    fun launchSpecialSetting(
        request: SystemPermissionRequest,
        onReturn: (SystemPermissionStatus) -> Unit,
    )
}

@Composable
internal fun rememberProjectIntroduction(dashboard: DashboardSessions): ProjectIntroduction? {
    val context = LocalContext.current.applicationContext
    val introduction =
        remember(context) {
            val prefs = context.getSharedPreferences("project_introduction", Context.MODE_PRIVATE)
            val upgraded =
                !prefs.contains("continued") &&
                    runCatching {
                        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
                        info.lastUpdateTime > info.firstInstallTime
                    }.getOrDefault(false)
            ProjectIntroduction(prefs, upgraded)
        }
    if (!introduction.pending) return null
    val configured =
        dashboard.account != null ||
            dashboard.resumeHome != null ||
            dashboard.legacyOffer != null ||
            dashboard.selected != null ||
            dashboard.servers.isNotEmpty() ||
            dashboard.switching != null
    if (configured) {
        SideEffect { introduction.finish() }
        return null
    }
    return introduction
}

/** A small, non-interactive pair of paths. Both start together and continue independently. */
@Composable
internal fun ProjectMark() {
    val colors = HermesDesign.colors
    val dimensions = HermesDesign.dimens
    Canvas(
        Modifier
            .size(dimensions.sizes.topBarHeight, dimensions.sizes.iconCanvas)
            .hermesEnter(enabled = true),
    ) {
        val start = Offset(size.width * 0.06f, size.height * 0.5f)
        val endX = size.width * 0.94f
        val radius = dimensions.spacing.xxs.toPx()

        fun branch(y: Float) =
            Path().apply {
                moveTo(start.x, start.y)
                cubicTo(size.width * 0.55f, start.y, size.width * 0.45f, y, endX, y)
            }
        val stroke = Stroke(width = radius, cap = StrokeCap.Round)
        val upper = size.height * 0.2f
        val lower = size.height * 0.8f
        drawPath(branch(lower), colors.tertiary, style = stroke)
        drawPath(branch(upper), colors.primary, style = stroke)
        drawCircle(colors.onSurface, radius * 1.5f, start)
        drawCircle(colors.primary, radius * 1.25f, Offset(endX, upper))
        drawCircle(colors.tertiary, radius * 1.25f, Offset(endX, lower))
    }
}

@Composable
internal fun ProjectHeading(
    title: String,
    modifier: Modifier = Modifier,
) {
    Text(
        title,
        modifier.fillMaxWidth().semantics { heading() },
        style = HermesDesign.typography.titleLarge,
        color = HermesDesign.colors.onSurface,
    )
}

@Composable
internal fun ProjectIdentity(welcome: Boolean = false) {
    val dimensions = HermesDesign.dimens
    val space = dimensions.spacing
    val largeText = HermesDesign.windowProfile.metrics.isLargeFont
    val title: @Composable () -> Unit = {
        Text(
            stringResource(R.string.app_name),
            modifier = Modifier.semantics { heading() },
            style = HermesDesign.typography.headlineMedium,
        )
    }
    if (largeText && welcome) {
        // Give the first lines to the title and the independent-client disclosure.
        title()
    } else if (largeText) {
        Column(verticalArrangement = Arrangement.spacedBy(space.sm)) {
            LauncherArtwork(dimensions.sizes.topBarHeight)
            title()
        }
    } else {
        Row(
            horizontalArrangement = Arrangement.spacedBy(space.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LauncherArtwork(dimensions.sizes.topBarHeight)
            title()
        }
    }
}

@Composable
private fun WelcomeConnections(
    compactHeight: Boolean,
    onContinue: (local: Boolean) -> Unit,
) {
    val space = HermesDesign.dimens.spacing
    val sizes = HermesDesign.dimens.sizes
    val type = HermesDesign.typography
    val localTitle = hermesString(AppStringKey.START_LOCAL_CHOICE)
    val localDetail = hermesString(AppStringKey.START_LOCAL_DETAIL)
    val remoteTitle = hermesString(AppStringKey.START_SERVER_CHOICE)
    val remoteDetail = hermesString(AppStringKey.START_SERVER_DETAIL)
    val text = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Measure the actual typeface and scale, including Android's non-linear large-text sizes.
        val lineWidth =
            with(LocalDensity.current) {
                maxOf(
                    text.measure(localTitle, type.titleMedium, softWrap = false).size.width,
                    text.measure(localDetail, type.bodyMedium, softWrap = false).size.width,
                    text.measure(remoteTitle, type.titleMedium, softWrap = false).size.width,
                    text.measure(remoteDetail, type.bodyMedium, softWrap = false).size.width,
                ).toDp()
            }
        val fullWidth = lineWidth + space.lg * 2 + sizes.iconButtonVisual + space.md
        val across = maxWidth >= maxOf(sizes.sheetLandscapeMaxWidth, fullWidth * 2 + space.md)
        val compactWidth = maxWidth < fullWidth
        val actions: @Composable (Modifier) -> Unit = { modifier ->
            WelcomeConnection(
                localTitle,
                localDetail,
                HermesIcon.Phone,
                compactWidth,
                compactHeight,
                modifier.testTag("welcome-local"),
            ) { onContinue(true) }
            WelcomeConnection(
                remoteTitle,
                remoteDetail,
                HermesIcon.Server,
                compactWidth,
                compactHeight,
                modifier.testTag("welcome-remote"),
            ) { onContinue(false) }
        }
        if (across) {
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(space.md),
            ) {
                actions(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(space.md)) {
                actions(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun WelcomeConnection(
    title: String,
    detail: String,
    icon: HermesIcon,
    compactWidth: Boolean,
    compactHeight: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val dimensions = HermesDesign.dimens
    val sizes = dimensions.sizes
    val space = dimensions.spacing
    val colors = HermesDesign.colors
    val shape = RoundedCornerShape(dimensions.radii.card)
    Row(
        modifier
            .matteTonalSurface(
                shape = shape,
                containerColor = colors.surfaceContainerLow,
                elevation = dimensions.elevation.none,
            ).clip(shape)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = sizes.minTouchTarget)
            .padding(
                horizontal = if (compactWidth) space.md else space.lg,
                vertical = if (compactHeight) space.sm else space.lg,
            ),
        horizontalArrangement = Arrangement.spacedBy(if (compactWidth) space.sm else space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (compactWidth) {
            HermesIconGlyph(icon, contentDescription = null, size = sizes.iconStandard, tint = colors.primary)
        } else {
            Box(
                Modifier
                    .size(sizes.iconButtonVisual)
                    .background(colors.primaryContainer, RoundedCornerShape(dimensions.radii.md)),
                contentAlignment = Alignment.Center,
            ) {
                HermesIconGlyph(icon, contentDescription = null, size = sizes.iconStandard, tint = colors.onPrimaryContainer)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(space.xs)) {
            // Both paragraphs and their accessibility layouts use the whole column beside the icon.
            // Let the height grow when a label needs another line.
            Text(
                title,
                modifier = Modifier.fillMaxWidth(),
                style = HermesDesign.typography.titleMedium,
                color = colors.onSurface,
            )
            Text(
                detail,
                modifier = Modifier.fillMaxWidth(),
                style = HermesDesign.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

/** Choosing a mode opens its form. Only an explicit link tap leaves the app. */
@Composable
internal fun ProjectWelcome(
    sharedCount: Int,
    onContinue: (local: Boolean) -> Unit,
    links: ProjectLinks = rememberProjectLinks(),
    introduction: ProjectIntroduction? = null,
    permissionHarness: FirstLaunchPermissionHarness? = null,
    targetLocalDefault: Boolean? = null,
) {
    val space = HermesDesign.dimens.spacing
    val colors = HermesDesign.colors
    val styles = HermesDesign.typography
    val scroll = rememberScrollState()
    val largeText = HermesDesign.windowProfile.metrics.isLargeFont
    var about by rememberSaveable { mutableStateOf(false) }
    var cancelActiveQueue by remember { mutableStateOf<(() -> Unit)?>(null) }
    val handleContinue: (Boolean) -> Unit = { local ->
        cancelActiveQueue?.invoke()
        onContinue(local)
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().statusBarsPadding().displayCutoutPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        if (about) {
            AboutHermes(onBack = { about = false }, signedIn = false, links = links)
            return@BoxWithConstraints
        }
        // Use the space above the first choice consistently. A changing Play status below must not move it.
        val short = maxHeight < 480.dp
        val compactHeight = short && largeText
        val inset = if (largeText || maxWidth < 360.dp) space.lg else space.xxl
        val sectionGap =
            when {
                compactHeight -> space.md
                short || largeText -> space.lg
                else -> space.xxl
            }
        Column(
            Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .verticalScroll(scroll)
                .navigationBarsPadding()
                .padding(
                    start = inset,
                    end = inset,
                    top =
                        when {
                            compactHeight -> space.sm
                            short || largeText -> space.md
                            else -> space.xxxl
                        },
                    bottom = space.xxl,
                ).testTag("project-welcome"),
            verticalArrangement = Arrangement.spacedBy(sectionGap),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(if (compactHeight) space.xs else space.sm)) {
                ProjectIdentity(welcome = true)
                Text(
                    hermesString(if (compactHeight) AppStringKey.START_UNOFFICIAL_SHORT else AppStringKey.START_UNOFFICIAL),
                    modifier = Modifier.testTag("project-disclosure"),
                    style = styles.bodyLarge,
                )
            }
            WelcomeConnections(compactHeight, handleContinue)
            if (sharedCount > 0) {
                Text(
                    hermesString(AppStringKey.START_SHARED_COUNT, sharedCount),
                    modifier = Modifier.fillMaxWidth(),
                    style = styles.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            if (introduction != null) {
                FirstLaunchCapabilitiesSection(
                    introduction = introduction,
                    permissionHarness = permissionHarness,
                    onRegisterCancel = { cancelActiveQueue = it },
                    onQueueFinished = {
                        if (targetLocalDefault != null) {
                            onContinue(targetLocalDefault)
                        }
                    },
                )
            }
            Column(
                modifier = Modifier.padding(top = if (short || largeText) space.xs else space.sm),
                verticalArrangement = Arrangement.spacedBy(space.sm),
            ) {
                ProjectMark()
                Text(
                    hermesString(AppStringKey.START_CREDIT),
                    modifier = Modifier.fillMaxWidth().semantics { heading() },
                    style = styles.titleMedium,
                    color = colors.onSurface,
                )
                Text(
                    hermesString(AppStringKey.START_OFFICIAL),
                    style = styles.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                OfficialMobileLink(links)
            }
            TextButton(
                onClick = { about = true },
                modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = HermesDesign.dimens.sizes.minTouchTarget),
            ) {
                Text(hermesString(AppStringKey.SETUP_ABOUT))
            }
        }
    }
}

@Composable
private fun FirstLaunchCapabilitiesSection(
    introduction: ProjectIntroduction,
    permissionHarness: FirstLaunchPermissionHarness?,
    onRegisterCancel: ((() -> Unit)?) -> Unit,
    onQueueFinished: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dims = HermesDesign.dimens
    val space = dims.spacing
    val scheme = MaterialTheme.colorScheme
    val stackActions = LocalDensity.current.fontScale >= 1.5f
    val includeUnknownAppSources =
        remember(context) {
            hasReleaseInstallPackagesPermission(context)
        }
    val capabilities =
        remember(includeUnknownAppSources) {
            firstLaunchSelectableCapabilities(includeUnknownAppSources = includeUnknownAppSources)
        }
    val watchedSpecialRequests =
        remember(capabilities) {
            capabilities
                .filter { it.kind == FirstLaunchCapabilityKind.SPECIAL_OS }
                .mapNotNull { cap ->
                    cap.specialDestination?.let { dest ->
                        SystemPermissionRequest(destination = dest, rationaleZh = cap.summaryZh)
                    }
                }
        }

    var selectedIds by rememberSaveable {
        mutableStateOf(introduction.selectedCapabilityIds.toList())
    }
    var queueSummaryNotice by rememberSaveable { mutableStateOf<String?>(null) }
    var showAllDetails by rememberSaveable { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var healthAvailability by remember { mutableStateOf(HealthConnectAvailability.Unavailable) }
    var healthGranted by remember { mutableStateOf<Set<String>>(emptySet()) }
    var healthLoaded by remember { mutableStateOf(false) }
    var queuedStepToLaunch by remember { mutableStateOf<FirstLaunchQueueStep?>(null) }
    var activeQueueStep by remember { mutableStateOf<FirstLaunchQueueStep?>(null) }
    var stepInFlight by remember { mutableStateOf(false) }
    var startingQueue by remember { mutableStateOf(false) }
    var startProbeJob by remember { mutableStateOf<Job?>(null) }
    var didAttemptResume by remember { mutableStateOf(false) }
    val queue = remember { FirstLaunchPermissionQueue() }

    fun finishQueue(cancelled: Boolean) {
        stepInFlight = false
        startingQueue = false
        startProbeJob = null
        queuedStepToLaunch = null
        activeQueueStep = null
        val summary = queue.summary()
        queueSummaryNotice = summary.statusNoticeZh
        introduction.completePermissionsSetup(
            selectedIds = selectedIds.toSet(),
            attemptedIds = summary.attemptedIds,
            skipped = cancelled,
        )
        refreshTick++
        onQueueFinished()
    }

    fun applyNextQueueStep(next: FirstLaunchQueueStep?) {
        stepInFlight = false
        activeQueueStep = next
        if (next == null) {
            finishQueue(cancelled = false)
        } else {
            introduction.saveActiveQueueState(
                selectedIds = selectedIds.toSet(),
                stepState = next.toPersistedState(),
                attemptedIds = queue.attemptedIds,
            )
            queuedStepToLaunch = next
        }
    }

    val permissionCoordinator =
        rememberSystemPermissionRouter(
            watchedRequests = watchedSpecialRequests,
            onReturnOutcome = { outcome ->
                if (permissionHarness == null && queue.currentStep is FirstLaunchQueueStep.SpecialSetting) {
                    val liveStatus =
                        when (outcome) {
                            is SystemPermissionReturnOutcome.GrantedNow,
                            is SystemPermissionReturnOutcome.UnchangedGranted,
                            -> SystemPermissionStatus.GRANTED
                            is SystemPermissionReturnOutcome.RevokedNow,
                            is SystemPermissionReturnOutcome.StillDenied,
                            -> SystemPermissionStatus.DENIED
                            is SystemPermissionReturnOutcome.CompletedReturn -> outcome.status
                        }
                    applyNextQueueStep(queue.onSpecialReturn(liveStatus))
                }
                refreshTick++
            },
        )
    val specialStatusesFromRouter by permissionCoordinator.statuses.collectAsState()

    val runtimeLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            if (queue.currentStep !is FirstLaunchQueueStep.RuntimeBatch) return@rememberLauncherForActivityResult
            val currentGranted =
                permissionHarness
                    ?.readSnapshot(context, capabilities)
                    ?.runtimeGranted
                    ?: readInstallRuntimePermissions(context)
            applyNextQueueStep(queue.onRuntimeResult(results, currentGranted))
            refreshTick++
        }

    val healthConnectLauncher =
        rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { grantedSet ->
            val activeHealth =
                queue.currentStep as? FirstLaunchQueueStep.HealthConnectBatch
                    ?: return@rememberLauncherForActivityResult
            applyNextQueueStep(queue.onHealthResult(grantedSet, activeHealth.permissions))
            refreshTick++
        }

    LaunchedEffect(context, permissionHarness, refreshTick) {
        if (permissionHarness != null) return@LaunchedEffect
        val probed = probeHealthConnectState(context)
        healthAvailability = probed.availability
        healthGranted = probed.granted
        healthLoaded = probed.loaded
    }

    LaunchedEffect(introduction, permissionHarness) {
        if (didAttemptResume || !introduction.queueActive || introduction.permissionsSetupDone || !introduction.pending) {
            return@LaunchedEffect
        }
        didAttemptResume = true
        val persisted = introduction.persistedQueueState
        val savedSelected = introduction.selectedCapabilityIds
        if (!persisted.active) {
            introduction.clearActiveQueueState()
            return@LaunchedEffect
        }
        startingQueue = true
        try {
            val liveSnapshot =
                if (permissionHarness != null) {
                    permissionHarness.readSnapshot(context, capabilities)
                } else {
                    val needsHealthProbe =
                        (
                            FirstLaunchSelectableCapability.HEALTH_CONNECT.id in savedSelected ||
                                persisted.currentStepKind == FirstLaunchQueueStep.KIND_HEALTH_CONNECT
                        ) &&
                            !healthLoaded
                    if (needsHealthProbe) {
                        val probed = probeHealthConnectState(context)
                        ensureActive()
                        healthAvailability = probed.availability
                        healthGranted = probed.granted
                        healthLoaded = probed.loaded
                    }
                    FirstLaunchPermissionSnapshot(
                        runtimeGranted = readInstallRuntimePermissions(context),
                        specialStatuses = permissionCoordinator.statuses.value,
                        healthAvailability = healthAvailability,
                        healthGranted = healthGranted,
                        healthLoaded = healthLoaded,
                    )
                }
            if (!introduction.queueActive || introduction.permissionsSetupDone || !introduction.pending) {
                return@LaunchedEffect
            }
            val nextStep =
                queue.reconcileAndResume(
                    persistedState = persisted,
                    selectedIds = savedSelected,
                    snapshot = liveSnapshot,
                    availableCapabilities = capabilities,
                    previouslyAttemptedIds = introduction.attemptedPermissionIds,
                )
            introduction.saveAttemptedPermissionIds(queue.attemptedIds)
            if (nextStep == null) {
                finishQueue(cancelled = false)
            } else {
                activeQueueStep = nextStep
                introduction.saveActiveQueueState(
                    selectedIds = savedSelected,
                    stepState = nextStep.toPersistedState(),
                    attemptedIds = queue.attemptedIds,
                )
                queuedStepToLaunch = nextStep
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            startingQueue = false
        }
    }

    val snapshot =
        remember(
            context,
            permissionHarness,
            capabilities,
            refreshTick,
            specialStatusesFromRouter,
            healthAvailability,
            healthGranted,
            healthLoaded,
        ) {
            if (permissionHarness != null) {
                permissionHarness.readSnapshot(context, capabilities)
            } else {
                FirstLaunchPermissionSnapshot(
                    runtimeGranted = readInstallRuntimePermissions(context),
                    specialStatuses = specialStatusesFromRouter,
                    healthAvailability = healthAvailability,
                    healthGranted = healthGranted,
                    healthLoaded = healthLoaded,
                )
            }
        }

    SideEffect {
        onRegisterCancel {
            startProbeJob?.cancel()
            startProbeJob = null
            startingQueue = false
            if (queue.isActive) {
                permissionCoordinator.cancelPending()
                val summary = queue.skipAll()
                stepInFlight = false
                queuedStepToLaunch = null
                activeQueueStep = null
                queueSummaryNotice = summary.statusNoticeZh
                introduction.completePermissionsSetup(
                    selectedIds = selectedIds.toSet(),
                    attemptedIds = summary.attemptedIds,
                    skipped = true,
                )
            }
        }
    }

    LaunchedEffect(queuedStepToLaunch) {
        val step = queuedStepToLaunch ?: return@LaunchedEffect
        queuedStepToLaunch = null
        stepInFlight = true
        introduction.saveActiveQueueState(
            selectedIds = selectedIds.toSet(),
            stepState = step.toPersistedState(),
            attemptedIds = queue.attemptedIds,
        )
        when (step) {
            is FirstLaunchQueueStep.RuntimeBatch -> {
                if (permissionHarness != null) {
                    permissionHarness.launchRuntimeBatch(step.permissions) { results ->
                        if (queue.currentStep !is FirstLaunchQueueStep.RuntimeBatch) return@launchRuntimeBatch
                        val currentGranted = permissionHarness.readSnapshot(context, capabilities).runtimeGranted
                        applyNextQueueStep(queue.onRuntimeResult(results, currentGranted))
                        refreshTick++
                    }
                } else {
                    try {
                        runtimeLauncher.launch(step.permissions.toTypedArray())
                    } catch (_: ActivityNotFoundException) {
                        applyNextQueueStep(queue.failCurrentStep(FirstLaunchStepResolution.DENIED))
                    } catch (_: SecurityException) {
                        applyNextQueueStep(queue.failCurrentStep(FirstLaunchStepResolution.DENIED))
                    } catch (_: IllegalStateException) {
                        applyNextQueueStep(queue.failCurrentStep(FirstLaunchStepResolution.DENIED))
                    }
                }
            }
            is FirstLaunchQueueStep.HealthConnectBatch -> {
                if (permissionHarness != null) {
                    permissionHarness.launchHealthConnect(step.permissions) { grantedSet ->
                        if (queue.currentStep !is FirstLaunchQueueStep.HealthConnectBatch) return@launchHealthConnect
                        applyNextQueueStep(queue.onHealthResult(grantedSet, step.permissions))
                        refreshTick++
                    }
                } else {
                    try {
                        healthConnectLauncher.launch(step.permissions)
                    } catch (_: ActivityNotFoundException) {
                        applyNextQueueStep(queue.failCurrentStep(FirstLaunchStepResolution.UNAVAILABLE))
                    } catch (_: SecurityException) {
                        applyNextQueueStep(queue.failCurrentStep(FirstLaunchStepResolution.UNAVAILABLE))
                    } catch (_: IllegalStateException) {
                        applyNextQueueStep(queue.failCurrentStep(FirstLaunchStepResolution.UNAVAILABLE))
                    }
                }
            }
            is FirstLaunchQueueStep.SpecialSetting -> {
                val request =
                    SystemPermissionRequest(
                        destination = step.destination,
                        rationaleZh = step.capability.summaryZh,
                    )
                if (permissionHarness != null) {
                    permissionHarness.launchSpecialSetting(request) { status ->
                        if (queue.currentStep !is FirstLaunchQueueStep.SpecialSetting) return@launchSpecialSetting
                        applyNextQueueStep(queue.onSpecialReturn(status))
                        refreshTick++
                    }
                } else {
                    val result = permissionCoordinator.launch(request)
                    if (result is SystemPermissionLaunchResult.Failed) {
                        applyNextQueueStep(queue.failCurrentStep(FirstLaunchStepResolution.UNAVAILABLE))
                    }
                }
            }
        }
    }

    fun launchQueueWithSnapshot(
        selectedSet: Set<String>,
        liveSnapshot: FirstLaunchPermissionSnapshot,
    ) {
        val firstStep =
            queue.start(
                selectedIds = selectedSet,
                snapshot = liveSnapshot,
                availableCapabilities = capabilities,
                previouslyAttemptedIds = introduction.attemptedPermissionIds,
            )
        if (firstStep == null) {
            finishQueue(cancelled = false)
        } else {
            activeQueueStep = firstStep
            introduction.saveActiveQueueState(
                selectedIds = selectedSet,
                stepState = firstStep.toPersistedState(),
                attemptedIds = queue.attemptedIds,
            )
            queuedStepToLaunch = firstStep
        }
    }

    fun startAuthorizationQueue() {
        if (startingQueue || stepInFlight || queue.isActive) return
        val selectedSet = selectedIds.toSet()
        val needsHealthProbe =
            permissionHarness == null &&
                FirstLaunchSelectableCapability.HEALTH_CONNECT.id in selectedSet &&
                !healthLoaded
        if (needsHealthProbe) {
            startingQueue = true
            startProbeJob =
                scope.launch {
                    val selfJob = coroutineContext[Job]
                    try {
                        val probed = probeHealthConnectState(context)
                        ensureActive()
                        healthAvailability = probed.availability
                        healthGranted = probed.granted
                        healthLoaded = probed.loaded
                        val freshSnapshot =
                            FirstLaunchPermissionSnapshot(
                                runtimeGranted = readInstallRuntimePermissions(context),
                                specialStatuses = permissionCoordinator.statuses.value,
                                healthAvailability = probed.availability,
                                healthGranted = probed.granted,
                                healthLoaded = probed.loaded,
                            )
                        launchQueueWithSnapshot(selectedSet, freshSnapshot)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } finally {
                        if (startProbeJob === selfJob) {
                            startProbeJob = null
                            startingQueue = false
                        }
                    }
                }
            return
        }
        val liveSnapshot =
            permissionHarness?.readSnapshot(context, capabilities) ?: snapshot
        launchQueueWithSnapshot(selectedSet, liveSnapshot)
    }

    fun skipPermissionsSetup() {
        startProbeJob?.cancel()
        startProbeJob = null
        startingQueue = false
        if (queue.isActive) {
            val summary = queue.skipAll()
            stepInFlight = false
            queuedStepToLaunch = null
            activeQueueStep = null
            queueSummaryNotice = summary.statusNoticeZh
            introduction.completePermissionsSetup(
                selectedIds = selectedIds.toSet(),
                attemptedIds = summary.attemptedIds,
                skipped = true,
            )
            onQueueFinished()
        } else {
            queueSummaryNotice = "已暂不开通，可随时在帮助中调整权限。"
            introduction.completePermissionsSetup(
                selectedIds = selectedIds.toSet(),
                attemptedIds = introduction.attemptedPermissionIds,
                skipped = true,
            )
            onQueueFinished()
        }
    }

    val cardShape = RoundedCornerShape(dims.radii.card)
    val selectedSet = selectedIds.toSet()
    val selectableIds = remember(capabilities) { capabilities.map(FirstLaunchSelectableCapability::id) }
    val allSelected = selectableIds.isNotEmpty() && selectableIds.all { it in selectedSet }

    Surface(
        modifier = Modifier.fillMaxWidth().testTag("first-launch-capabilities-card"),
        shape = cardShape,
        color = scheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(space.md),
            verticalArrangement = Arrangement.spacedBy(space.sm),
        ) {
            if (!introduction.permissionsSetupDone || activeQueueStep != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(space.sm),
                ) {
                    Text(
                        text = "可选手机功能与权限",
                        modifier = Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                        color = scheme.onSurface,
                    )
                    TextButton(
                        onClick = {
                            selectedIds = if (allSelected) emptyList() else selectableIds
                        },
                        enabled = !queue.isActive && !startingQueue,
                        modifier = Modifier.testTag("first-launch-select-all"),
                    ) {
                        Text(if (allSelected) "清空" else "全选")
                    }
                }
                Text(
                    text = "仅开启手机系统权限，不自动授权给任何 Bot。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )

                activeQueueStep?.let { step ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().testTag("first-launch-queue-progress"),
                        shape = RoundedCornerShape(dims.radii.md),
                        color = scheme.secondaryContainer,
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(space.sm),
                            verticalArrangement = Arrangement.spacedBy(space.xs),
                        ) {
                            Text(
                                text = "正在处理 ${queue.stepIndex}/${queue.totalSteps}：${step.labelZh}",
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSecondaryContainer,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                TextButton(
                                    onClick = {
                                        permissionCoordinator.cancelPending()
                                        applyNextQueueStep(queue.skipCurrent())
                                    },
                                    modifier = Modifier.testTag("first-launch-queue-skip-step"),
                                ) {
                                    Text("跳过当前")
                                }
                                TextButton(
                                    onClick = {
                                        permissionCoordinator.cancelPending()
                                        skipPermissionsSetup()
                                    },
                                    modifier = Modifier.testTag("first-launch-queue-skip-all"),
                                ) {
                                    Text("稍后再说")
                                }
                            }
                        }
                    }
                }

                capabilities.forEach { capability ->
                    val checked = capability.id in selectedSet
                    val badge =
                        firstLaunchCapabilityBadge(
                            capability = capability,
                            snapshot = snapshot,
                            attemptedIds = introduction.attemptedPermissionIds,
                            showHealthLoading = permissionHarness == null,
                        )
                    FirstLaunchSelectableRow(
                        capability = capability,
                        checked = checked,
                        badge = badge,
                        enabled = !queue.isActive && !startingQueue,
                        onCheckedChange = { wantChecked ->
                            selectedIds =
                                if (wantChecked) {
                                    (selectedSet + capability.id).toList()
                                } else {
                                    (selectedSet - capability.id).toList()
                                }
                        },
                    )
                }

                if (stackActions) {
                    Column(verticalArrangement = Arrangement.spacedBy(space.xs)) {
                        HermesButton(
                            text =
                                if (selectedSet.isEmpty()) {
                                    "开始授权并继续"
                                } else {
                                    "开始授权（${selectedSet.size}）并继续"
                                },
                            onClick = ::startAuthorizationQueue,
                            enabled = selectedSet.isNotEmpty() && !queue.isActive && !startingQueue,
                            modifier = Modifier.fillMaxWidth().testTag("first-launch-start-queue"),
                            maxLines = Int.MAX_VALUE,
                            centerWrappedLabel = true,
                        )
                        HermesButton(
                            text = "暂不开通",
                            onClick = ::skipPermissionsSetup,
                            style = HermesButtonStyle.Text,
                            modifier = Modifier.fillMaxWidth().testTag("first-launch-skip-permissions"),
                            maxLines = Int.MAX_VALUE,
                            centerWrappedLabel = true,
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(space.sm, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HermesButton(
                            text = "暂不开通",
                            onClick = ::skipPermissionsSetup,
                            style = HermesButtonStyle.Text,
                            modifier = Modifier.testTag("first-launch-skip-permissions"),
                        )
                        HermesButton(
                            text =
                                if (selectedSet.isEmpty()) {
                                    "开始授权并继续"
                                } else {
                                    "开始授权（${selectedSet.size}）并继续"
                                },
                            onClick = ::startAuthorizationQueue,
                            enabled = selectedSet.isNotEmpty() && !queue.isActive && !startingQueue,
                            modifier = Modifier.testTag("first-launch-start-queue"),
                        )
                    }
                }
            }

            queueSummaryNotice?.let { notice ->
                Text(
                    text = notice,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag("first-launch-queue-summary")
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }

            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = dims.sizes.minTouchTarget)
                        .clip(RoundedCornerShape(dims.radii.md))
                        .clickable(role = Role.Button) { showAllDetails = !showAllDetails }
                        .testTag("first-launch-all-permissions-disclosure")
                        .padding(horizontal = space.xs, vertical = space.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(space.xs),
            ) {
                Text(
                    text = if (showAllDetails) "收起全部系统权限明细" else "查看全部系统权限明细",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                )
                HermesIconGlyph(
                    if (showAllDetails) HermesIcon.ChevronDown else HermesIcon.ChevronRight,
                    contentDescription = null,
                    size = dims.sizes.iconMedium,
                    tint = scheme.primary,
                )
            }

            if (showAllDetails) {
                FirstLaunchPermissionsDetailsBlock(snapshot = snapshot, includeUnknownAppSources = includeUnknownAppSources)
            }
        }
    }
}

@Composable
private fun FirstLaunchSelectableRow(
    capability: FirstLaunchSelectableCapability,
    checked: Boolean,
    badge: String?,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val dims = HermesDesign.dimens
    val space = dims.spacing
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = dims.sizes.minTouchTarget)
                .clip(shape)
                .background(scheme.surfaceContainer, shape)
                .border(1.dp, scheme.outlineVariant.copy(alpha = 0.3f), shape)
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = onCheckedChange,
                ).padding(horizontal = space.sm, vertical = space.xs)
                .testTag("first-launch-cap-${capability.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(space.xs),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = capability.titleZh,
                style = MaterialTheme.typography.titleSmall,
                color = scheme.onSurface,
            )
            Text(
                text = capability.summaryZh,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
        badge?.let { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FirstLaunchPermissionsDetailsBlock(
    snapshot: FirstLaunchPermissionSnapshot,
    includeUnknownAppSources: Boolean,
) {
    val space = HermesDesign.dimens.spacing
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = space.xs).testTag("first-launch-all-permissions-details"),
        verticalArrangement = Arrangement.spacedBy(space.sm),
    ) {
        FirstLaunchPermissionCategory.entries.forEach { category ->
            val entries = FirstLaunchPermissionsCatalog.allEntries.filter { it.category == category }
            Column(verticalArrangement = Arrangement.spacedBy(space.xxs)) {
                Text(
                    text = "${category.titleZh}（${entries.size}）",
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                )
                entries.forEach { entry ->
                    val status = FirstLaunchPermissionsCatalog.evaluateEntryStatus(entry, snapshot)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(space.xs),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = entry.labelZh,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurface,
                        )
                        Text(
                            text = status.labelZh,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (includeUnknownAppSources) {
            Text(
                text = "当前正式版额外声明「安装未知应用」，仅在检查到客户端更新时使用。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = FIRST_LAUNCH_RELEASE_UPDATE_NOTE,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}

private data class HealthConnectProbeResult(
    val availability: HealthConnectAvailability,
    val granted: Set<String>,
    val loaded: Boolean,
)

private suspend fun probeHealthConnectState(context: Context): HealthConnectProbeResult =
    withContext(Dispatchers.IO) {
        val sdkStatus =
            try {
                HealthConnectClient.getSdkStatus(context.applicationContext)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withContext HealthConnectProbeResult(
                    availability = HealthConnectAvailability.Unavailable,
                    granted = emptySet(),
                    loaded = false,
                )
            }
        val availability =
            when (sdkStatus) {
                HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.Available
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                    HealthConnectAvailability.ProviderUpdateRequired
                else -> HealthConnectAvailability.Unavailable
            }
        if (sdkStatus != HealthConnectClient.SDK_AVAILABLE) {
            return@withContext HealthConnectProbeResult(
                availability = availability,
                granted = emptySet(),
                loaded = true,
            )
        }
        val fetched =
            try {
                val client = HealthConnectClient.getOrCreate(context.applicationContext)
                client.permissionController.getGrantedPermissions()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        HealthConnectProbeResult(
            availability = availability,
            granted = fetched.orEmpty(),
            loaded = fetched != null,
        )
    }

internal fun firstLaunchCapabilityBadge(
    capability: FirstLaunchSelectableCapability,
    snapshot: FirstLaunchPermissionSnapshot,
    attemptedIds: Set<String>,
    showHealthLoading: Boolean = true,
): String? =
    when (capability.kind) {
        FirstLaunchCapabilityKind.RUNTIME ->
            when {
                capability.runtimePermissions.all { snapshot.runtimeGranted[it] == true } -> "已开启"
                capability == FirstLaunchSelectableCapability.MEDIA &&
                    snapshot.runtimeGranted[Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED] == true &&
                    snapshot.runtimeGranted[Manifest.permission.READ_MEDIA_IMAGES] != true -> "已允许所选图片"
                capability.id in attemptedIds -> "已处理"
                else -> null
            }
        FirstLaunchCapabilityKind.HEALTH_CONNECT ->
            when {
                showHealthLoading && !snapshot.healthLoaded -> "检测中"
                snapshot.healthAvailability == HealthConnectAvailability.ProviderUpdateRequired -> "需更新"
                snapshot.healthAvailability != HealthConnectAvailability.Available -> "设备未提供"
                snapshot.healthLoaded &&
                    FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames.all { it in snapshot.healthGranted } -> "已开启"
                capability.id in attemptedIds -> "已处理"
                else -> null
            }
        FirstLaunchCapabilityKind.SPECIAL_OS -> {
            val dest = capability.specialDestination
            when {
                dest != null && snapshot.specialStatuses[dest] == SystemPermissionStatus.GRANTED -> "已开启"
                dest != null && snapshot.specialStatuses[dest] == SystemPermissionStatus.UNAVAILABLE_ON_DEVICE -> "设备未提供"
                capability.id in attemptedIds -> "已处理"
                else -> null
            }
        }
    }

private fun readInstallRuntimePermissions(context: Context): Map<String, Boolean> =
    FirstLaunchPermissionsCatalog.allBatchableRuntimePermissions.associateWith { permission ->
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

private fun hasReleaseInstallPackagesPermission(context: Context): Boolean =
    runCatching {
        val info =
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        info.requestedPermissions?.contains(FIRST_LAUNCH_RELEASE_INSTALL_PACKAGES_PERMISSION) == true
    }.getOrDefault(false)
