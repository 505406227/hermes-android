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
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.runtime.withFrameNanos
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
import java.io.File
import java.util.UUID

internal enum class FirstLaunchNotificationOptInState(
    val persistedValue: String,
) {
    NONE("none"),
    PENDING("pending"),
    CONSUMED("consumed"),
    DECLINED("declined"),
    ;

    companion object {
        fun fromPersisted(raw: String?): FirstLaunchNotificationOptInState = entries.firstOrNull { it.persistedValue == raw } ?: NONE
    }
}

internal data class FirstLaunchNotificationOptInResult(
    val attempted: Boolean,
    val consumed: Boolean,
    val enabledResultReminders: Boolean,
    val enabledPromptReminders: Boolean,
)

/**
 * Pure one-shot transition that applies a welcome-screen notification opt-in
 * strictly to the first logged-in account, consuming the slot synchronously before
 * toggling either preference so retries, opt-outs, or 2nd+ accounts never re-enable.
 */
internal fun applyFirstLaunchNotificationOptInIfPending(
    introPrefs: SharedPreferences,
    upgraded: Boolean,
    hasActiveSession: Boolean,
    hasExistingAccountHistory: Boolean = false,
    resultChannelAvailable: Boolean,
    promptChannelAvailable: Boolean,
    hasExistingResultSetting: Boolean,
    hasExistingPromptSetting: Boolean,
    enableResultReminders: () -> Boolean,
    enablePromptReminders: () -> Boolean,
): FirstLaunchNotificationOptInResult {
    synchronized(introPrefs) {
        val currentState =
            FirstLaunchNotificationOptInState.fromPersisted(
                introPrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null),
            )
        if (currentState != FirstLaunchNotificationOptInState.PENDING) {
            return FirstLaunchNotificationOptInResult(
                attempted = false,
                consumed = false,
                enabledResultReminders = false,
                enabledPromptReminders = false,
            )
        }
        if (upgraded || hasExistingAccountHistory) {
            introPrefs.edit(commit = true) {
                putString(
                    ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE,
                    FirstLaunchNotificationOptInState.CONSUMED.persistedValue,
                )
            }
            return FirstLaunchNotificationOptInResult(
                attempted = false,
                consumed = true,
                enabledResultReminders = false,
                enabledPromptReminders = false,
            )
        }
        if (!hasActiveSession) {
            return FirstLaunchNotificationOptInResult(
                attempted = false,
                consumed = false,
                enabledResultReminders = false,
                enabledPromptReminders = false,
            )
        }
        val claimed =
            introPrefs
                .edit()
                .putString(
                    ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE,
                    FirstLaunchNotificationOptInState.CONSUMED.persistedValue,
                ).commit()
        if (!claimed) {
            return FirstLaunchNotificationOptInResult(
                attempted = false,
                consumed = false,
                enabledResultReminders = false,
                enabledPromptReminders = false,
            )
        }
        val resultEnabled =
            if (resultChannelAvailable && !hasExistingResultSetting) {
                enableResultReminders()
            } else {
                false
            }
        val promptEnabled =
            if (promptChannelAvailable && !hasExistingPromptSetting) {
                enablePromptReminders()
            } else {
                false
            }
        return FirstLaunchNotificationOptInResult(
            attempted = true,
            consumed = true,
            enabledResultReminders = resultEnabled,
            enabledPromptReminders = promptEnabled,
        )
    }
}

internal fun isUpgradedInstall(
    context: Context,
    prefs: SharedPreferences,
): Boolean =
    !prefs.contains(ProjectIntroduction.KEY_CONTINUED) &&
        !prefs.contains(ProjectIntroduction.KEY_PERMISSIONS_SETUP_DONE) &&
        runCatching {
            val info =
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            info.lastUpdateTime > info.firstInstallTime
        }.getOrDefault(false)

internal fun hasOtherPersistedAccountHistory(
    localSpaceEntries: Map<String, *>,
    preferenceFileNames: Set<String>,
    currentIdentity: String,
    currentStorageKey: String,
): Boolean {
    if (localSpaceEntries.any { (key, value) -> key != currentIdentity || (value != null && value != "primary") }) {
        return true
    }
    val currentUuid = UUID.nameUUIDFromBytes(currentStorageKey.encodeToByteArray()).toString()
    val currentResultPref = "mo.results.$currentUuid"
    val currentPromptPref = "mo.private_prompt_notices.$currentUuid"
    return preferenceFileNames.any { raw ->
        val name = raw.removeSuffix(".bak").removeSuffix(".xml")
        (name.startsWith("mo.results.") && name != currentResultPref) ||
            (name.startsWith("mo.private_prompt_notices.") && name != currentPromptPref)
    }
}

private fun hasPersistedOtherAccountHistory(
    context: Context,
    account: DashboardAccount,
): Boolean {
    val spaces = context.getSharedPreferences("mo_dashboard_local_spaces", Context.MODE_PRIVATE).all
    val prefNames =
        runCatching {
            File(context.dataDir, "shared_prefs").list()?.toSet().orEmpty()
        }.getOrDefault(emptySet())
    return hasOtherPersistedAccountHistory(
        localSpaceEntries = spaces,
        preferenceFileNames = prefNames,
        currentIdentity = account.storage.identity,
        currentStorageKey = account.storage.key,
    )
}

/**
 * Applies a persisted first-launch notification opt-in once when the first account becomes active.
 * Never registers relay push, Firebase, or any Bot grant.
 */
internal fun applyPendingFirstLaunchNotificationOptIn(
    context: Context,
    account: DashboardAccount,
): FirstLaunchNotificationOptInResult {
    val appContext = context.applicationContext
    val introPrefs = appContext.getSharedPreferences(ProjectIntroduction.PREFS_NAME, Context.MODE_PRIVATE)
    if (introPrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null) !=
        FirstLaunchNotificationOptInState.PENDING.persistedValue
    ) {
        return FirstLaunchNotificationOptInResult(
            attempted = false,
            consumed = false,
            enabledResultReminders = false,
            enabledPromptReminders = false,
        )
    }
    val owner = account.api.reminderOwner(account.storage.key)
    val isActive = DashboardSessions.get(appContext).account === account && account.api.hasSession() && owner != null
    val inbox = ResultInboxStore.get(appContext, account.storage.key)
    return applyFirstLaunchNotificationOptInIfPending(
        introPrefs = introPrefs,
        upgraded = isUpgradedInstall(appContext, introPrefs),
        hasActiveSession = isActive,
        hasExistingAccountHistory = hasPersistedOtherAccountHistory(appContext, account),
        resultChannelAvailable = notificationAvailable(appContext, ResultReminders.CHANNEL),
        promptChannelAvailable = notificationAvailable(appContext, PROMPT_NOTICE_CHANNEL),
        hasExistingResultSetting = inbox.hasNotificationsSetting(),
        hasExistingPromptSetting = appContext.hasPromptNoticesSetting(account),
        enableResultReminders = { owner != null && inbox.setNotificationsEnabled(owner, true) },
        enablePromptReminders = { appContext.setPromptNoticesEnabled(account, true) },
    )
}

/**
 * Installation-wide acknowledgement and first-install permission queue persistence.
 * Neither account switch, reset, nor replaying contextual help re-triggers it.
 */
internal class ProjectIntroduction(
    private val prefs: SharedPreferences,
    private val upgraded: Boolean,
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

    var notificationOptInState by mutableStateOf(
        if (upgraded) {
            FirstLaunchNotificationOptInState.CONSUMED
        } else {
            FirstLaunchNotificationOptInState.fromPersisted(prefs.getString(KEY_NOTIF_OPT_IN_STATE, null))
        },
    )
        private set

    var notificationsGrantedInQueue by mutableStateOf(
        queueActive && prefs.getBoolean(KEY_NOTIF_GRANTED_IN_QUEUE, false),
    )
        private set

    fun finish() {
        val hadActiveQueue =
            queueActive ||
                prefs.contains(KEY_QUEUE_ACTIVE) ||
                prefs.contains(KEY_NOTIF_GRANTED_IN_QUEUE)
        queueActive = false
        notificationsGrantedInQueue = false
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
                remove(KEY_NOTIF_GRANTED_IN_QUEUE)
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
        notificationsGranted: Boolean = notificationsGrantedInQueue,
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
        notificationsGrantedInQueue = notificationsGranted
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
            if (notificationsGranted) {
                putBoolean(KEY_NOTIF_GRANTED_IN_QUEUE, true)
            } else {
                remove(KEY_NOTIF_GRANTED_IN_QUEUE)
            }
        }
    }

    fun clearActiveQueueState() {
        val hadActive =
            queueActive ||
                prefs.contains(KEY_QUEUE_ACTIVE) ||
                prefs.contains(KEY_QUEUE_CURRENT_STEP_KIND) ||
                prefs.contains(KEY_QUEUE_CURRENT_STEP_ID) ||
                prefs.contains(KEY_QUEUE_CURRENT_STEP_PERMS) ||
                prefs.contains(KEY_NOTIF_GRANTED_IN_QUEUE)
        queueActive = false
        notificationsGrantedInQueue = false
        persistedQueueState = FirstLaunchPersistedQueueState()
        if (!hadActive) return
        prefs.edit {
            remove(KEY_QUEUE_ACTIVE)
            remove(KEY_QUEUE_CURRENT_STEP_KIND)
            remove(KEY_QUEUE_CURRENT_STEP_ID)
            remove(KEY_QUEUE_CURRENT_STEP_PERMS)
            remove(KEY_NOTIF_GRANTED_IN_QUEUE)
        }
    }

    fun completePermissionsSetup(
        selectedIds: Set<String>,
        attemptedIds: Set<String>,
        skipped: Boolean,
        notificationsGranted: Boolean = false,
    ) {
        val mergedAttempted = attemptedPermissionIds + attemptedIds
        val cleanSelected = selectedIds.filterTo(linkedSetOf(), String::isNotBlank)
        val shouldArmNotifOptIn =
            !upgraded &&
                notificationOptInState == FirstLaunchNotificationOptInState.NONE &&
                !skipped &&
                notificationsGranted &&
                FirstLaunchSelectableCapability.NOTIFICATIONS.id in cleanSelected
        val nextOptInState =
            when {
                upgraded -> FirstLaunchNotificationOptInState.CONSUMED
                notificationOptInState != FirstLaunchNotificationOptInState.NONE -> notificationOptInState
                shouldArmNotifOptIn -> FirstLaunchNotificationOptInState.PENDING
                else -> FirstLaunchNotificationOptInState.DECLINED
            }
        permissionsSetupDone = true
        permissionsSkipped = skipped
        queueActive = false
        notificationsGrantedInQueue = false
        notificationOptInState = nextOptInState
        persistedQueueState = FirstLaunchPersistedQueueState()
        selectedCapabilityIds = cleanSelected
        attemptedPermissionIds = mergedAttempted
        prefs.edit(commit = true) {
            putBoolean(KEY_PERMISSIONS_SETUP_DONE, true)
            putBoolean(KEY_PERMISSIONS_SETUP_SKIPPED, skipped)
            putStringSet(KEY_SELECTED_CAPABILITIES, cleanSelected.toCollection(HashSet()))
            putStringSet(KEY_ATTEMPTED_PERMISSIONS, mergedAttempted.toCollection(HashSet()))
            if (!upgraded) {
                putString(KEY_NOTIF_OPT_IN_STATE, nextOptInState.persistedValue)
            }
            remove(KEY_QUEUE_ACTIVE)
            remove(KEY_QUEUE_CURRENT_STEP_KIND)
            remove(KEY_QUEUE_CURRENT_STEP_ID)
            remove(KEY_QUEUE_CURRENT_STEP_PERMS)
            remove(KEY_NOTIF_GRANTED_IN_QUEUE)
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
        internal const val KEY_NOTIF_OPT_IN_STATE = "notif_opt_in_state"
        internal const val KEY_NOTIF_GRANTED_IN_QUEUE = "notif_granted_in_queue"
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
            val prefs = context.getSharedPreferences(ProjectIntroduction.PREFS_NAME, Context.MODE_PRIVATE)
            ProjectIntroduction(prefs, isUpgradedInstall(context, prefs))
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
    val locale = LocalHermesLocale.current
    val appTitle = if (locale == HermesLocale.ZH_CN) stringResource(R.string.app_name) else "Hermes Android"
    val title: @Composable () -> Unit = {
        Text(
            appTitle,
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

private enum class ContinueQueueResult {
    STARTED,
    ALREADY_STARTING,
    NOT_STARTED,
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
    SelfAppControlGuard.ProtectScreen()
    val space = HermesDesign.dimens.spacing
    val colors = HermesDesign.colors
    val styles = HermesDesign.typography
    val scroll = rememberScrollState()
    val largeText = HermesDesign.windowProfile.metrics.isLargeFont
    var about by rememberSaveable { mutableStateOf(false) }
    var showAllDetails by rememberSaveable { mutableStateOf(false) }
    var detailsExpandToken by rememberSaveable { mutableIntStateOf(0) }
    var lastScrolledExpandToken by rememberSaveable { mutableIntStateOf(0) }
    var pendingLocalTarget by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var cancelActiveQueue by remember { mutableStateOf<(() -> Unit)?>(null) }
    var startContinueQueue by remember { mutableStateOf<(() -> ContinueQueueResult)?>(null) }
    val handleContinue: (Boolean) -> Unit = { local ->
        val launcher = startContinueQueue
        val hadPendingTarget = pendingLocalTarget != null
        if (introduction != null && !introduction.permissionsSetupDone && launcher != null) {
            pendingLocalTarget = local
            when (launcher()) {
                ContinueQueueResult.STARTED -> Unit
                ContinueQueueResult.ALREADY_STARTING -> {
                    if (!hadPendingTarget) {
                        pendingLocalTarget = null
                        cancelActiveQueue?.invoke()
                        onContinue(local)
                    }
                }
                ContinueQueueResult.NOT_STARTED -> {
                    pendingLocalTarget = null
                    cancelActiveQueue?.invoke()
                    onContinue(local)
                }
            }
        } else {
            pendingLocalTarget = null
            cancelActiveQueue?.invoke()
            onContinue(local)
        }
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
                    showAllDetails = showAllDetails,
                    onToggleAllDetails = {
                        val expanding = !showAllDetails
                        showAllDetails = expanding
                        if (expanding) detailsExpandToken++
                    },
                    detailsExpandToken = detailsExpandToken,
                    lastScrolledExpandToken = lastScrolledExpandToken,
                    onExpandTokenHandled = { token ->
                        if (token > lastScrolledExpandToken) lastScrolledExpandToken = token
                    },
                    onRegisterCancel = { cancelActiveQueue = it },
                    onRegisterContinueQueue = { startContinueQueue = it },
                    onClearPendingContinueTarget = { pendingLocalTarget = null },
                    onQueueFinished = {
                        val target = pendingLocalTarget ?: targetLocalDefault
                        if (target != null) {
                            pendingLocalTarget = null
                            onContinue(target)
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

internal data class FirstLaunchUiStrings(
    val cardTitle: String,
    val selectAll: String,
    val clearAll: String,
    val osVsBotHint: String,
    val notificationsOptInHint: String,
    val skipStep: String,
    val skipAll: String,
    val skipForNow: String,
    val skippedNotice: String,
    val showDetails: String,
    val hideDetails: String,
    val progressStep: (Int, Int, String) -> String,
    val startSelected: (Int) -> String,
    val categoryHeading: (String, Int) -> String,
)

internal fun firstLaunchUiStrings(locale: HermesLocale): FirstLaunchUiStrings =
    if (locale == HermesLocale.ZH_CN) {
        FirstLaunchUiStrings(
            cardTitle = "可选手机功能与权限",
            selectAll = "全选",
            clearAll = "清空",
            osVsBotHint = "仅开启手机系统权限，不自动授权给任何 Bot。",
            notificationsOptInHint =
                "已选通知提醒：允许后，首个登录账号将自动开启任务完成与待处理审批/追问提醒" +
                    "（应用在线时提醒；退出后的推送需另行开启）。",
            skipStep = "跳过当前",
            skipAll = "稍后再说",
            skipForNow = "暂不设置",
            skippedNotice = "已暂不设置，可随时在帮助中调整权限。",
            showDetails = "查看全部系统权限明细",
            hideDetails = "收起全部系统权限明细",
            progressStep = { index, total, label -> "正在处理 $index/$total：$label" },
            startSelected = { count -> if (count == 0) "设置所选权限" else "设置所选权限（$count）" },
            categoryHeading = { title, count -> "$title（$count）" },
        )
    } else {
        FirstLaunchUiStrings(
            cardTitle = "Optional phone features & permissions",
            selectAll = "Select all",
            clearAll = "Clear",
            osVsBotHint = "OS permissions only. No Bot is granted access automatically.",
            notificationsOptInHint =
                "Notifications selected: if allowed, your first signed-in account turns on task-finished " +
                    "and pending approval/question alerts (while open; push when closed needs separate setup).",
            skipStep = "Skip this",
            skipAll = "Later",
            skipForNow = "Skip for now",
            skippedNotice = "Skipped for now. You can adjust permissions anytime in Help.",
            showDetails = "View all system permissions",
            hideDetails = "Hide all system permissions",
            progressStep = { index, total, label -> "Setting up $index/$total: $label" },
            startSelected = { count -> if (count == 0) "Set up selected" else "Set up selected ($count)" },
            categoryHeading = { title, count -> "$title ($count)" },
        )
    }

@Composable
private fun FirstLaunchCapabilitiesSection(
    introduction: ProjectIntroduction,
    permissionHarness: FirstLaunchPermissionHarness?,
    showAllDetails: Boolean,
    onToggleAllDetails: () -> Unit,
    detailsExpandToken: Int,
    lastScrolledExpandToken: Int,
    onExpandTokenHandled: (Int) -> Unit,
    onRegisterCancel: ((() -> Unit)?) -> Unit,
    onRegisterContinueQueue: ((() -> ContinueQueueResult)?) -> Unit,
    onClearPendingContinueTarget: () -> Unit,
    onQueueFinished: () -> Unit,
) {
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val strings = remember(locale) { firstLaunchUiStrings(locale) }
    val zhStrings = remember { firstLaunchUiStrings(HermesLocale.ZH_CN) }
    val enStrings = remember { firstLaunchUiStrings(HermesLocale.EN) }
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
    var queueSummaryNoticeZh by rememberSaveable { mutableStateOf<String?>(null) }
    var queueSummaryNoticeEn by rememberSaveable { mutableStateOf<String?>(null) }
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

    fun latestNotificationsGranted(): Boolean =
        if (permissionHarness != null) {
            permissionHarness
                .readSnapshot(context, capabilities)
                .runtimeGranted[Manifest.permission.POST_NOTIFICATIONS] == true
        } else {
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        }

    fun notificationsOptInGrantedInQueue(): Boolean {
        val selected = selectedIds.toSet()
        if (FirstLaunchSelectableCapability.NOTIFICATIONS.id !in selected) return false
        val outcome = queue.outcomeFor(FirstLaunchSelectableCapability.NOTIFICATIONS.id)
        return outcome == FirstLaunchStepResolution.GRANTED || introduction.notificationsGrantedInQueue
    }

    fun finishQueue(cancelled: Boolean) {
        stepInFlight = false
        startingQueue = false
        startProbeJob = null
        queuedStepToLaunch = null
        activeQueueStep = null
        val summary = queue.summary()
        queueSummaryNoticeZh = summary.statusNoticeZh
        queueSummaryNoticeEn = summary.statusNoticeEn
        val notificationsGranted =
            !cancelled &&
                notificationsOptInGrantedInQueue() &&
                latestNotificationsGranted()
        introduction.completePermissionsSetup(
            selectedIds = selectedIds.toSet(),
            attemptedIds = summary.attemptedIds,
            skipped = cancelled,
            notificationsGranted = notificationsGranted,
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
                notificationsGranted = notificationsOptInGrantedInQueue(),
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
            context.recordMicrophoneResult(results)
            if (queue.currentStep !is FirstLaunchQueueStep.RuntimeBatch) {
                refreshTick++
                return@rememberLauncherForActivityResult
            }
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
                    notificationsGranted =
                        FirstLaunchSelectableCapability.NOTIFICATIONS.id in savedSelected &&
                            (
                                queue.outcomeFor(FirstLaunchSelectableCapability.NOTIFICATIONS.id) ==
                                    FirstLaunchStepResolution.GRANTED ||
                                    introduction.notificationsGrantedInQueue
                            ),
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
                queueSummaryNoticeZh = summary.statusNoticeZh
                queueSummaryNoticeEn = summary.statusNoticeEn
                introduction.completePermissionsSetup(
                    selectedIds = selectedIds.toSet(),
                    attemptedIds = summary.attemptedIds,
                    skipped = true,
                    notificationsGranted = false,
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
            notificationsGranted = notificationsOptInGrantedInQueue(),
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
                        val requestable = requestableRuntimePermissions(step.permissions, context.microphonePermission())
                        if (requestable.isEmpty()) {
                            applyNextQueueStep(queue.onRuntimeResult(emptyMap(), readInstallRuntimePermissions(context)))
                            refreshTick++
                        } else {
                            runtimeLauncher.launch(requestable.toTypedArray())
                        }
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
                notificationsGranted =
                    FirstLaunchSelectableCapability.NOTIFICATIONS.id in selectedSet &&
                        queue.outcomeFor(FirstLaunchSelectableCapability.NOTIFICATIONS.id) ==
                        FirstLaunchStepResolution.GRANTED,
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

    SideEffect {
        onRegisterContinueQueue {
            when {
                selectedIds.isEmpty() || introduction.permissionsSetupDone || queue.isActive ->
                    ContinueQueueResult.NOT_STARTED
                startingQueue || stepInFlight ->
                    ContinueQueueResult.ALREADY_STARTING
                else -> {
                    startAuthorizationQueue()
                    ContinueQueueResult.STARTED
                }
            }
        }
    }

    DisposableEffect(introduction) {
        onDispose {
            onRegisterCancel(null)
            onRegisterContinueQueue(null)
            if (!introduction.queueActive) {
                onClearPendingContinueTarget()
            }
        }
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
            queueSummaryNoticeZh = summary.statusNoticeZh
            queueSummaryNoticeEn = summary.statusNoticeEn
            introduction.completePermissionsSetup(
                selectedIds = selectedIds.toSet(),
                attemptedIds = summary.attemptedIds,
                skipped = true,
                notificationsGranted = false,
            )
            onQueueFinished()
        } else {
            queueSummaryNoticeZh = zhStrings.skippedNotice
            queueSummaryNoticeEn = enStrings.skippedNotice
            introduction.completePermissionsSetup(
                selectedIds = selectedIds.toSet(),
                attemptedIds = introduction.attemptedPermissionIds,
                skipped = true,
                notificationsGranted = false,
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
                        text = strings.cardTitle,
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
                        Text(if (allSelected) strings.clearAll else strings.selectAll)
                    }
                }
                Text(
                    text = strings.osVsBotHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                if (FirstLaunchSelectableCapability.NOTIFICATIONS.id in selectedSet) {
                    Text(
                        text = strings.notificationsOptInHint,
                        modifier = Modifier.fillMaxWidth().testTag("first-launch-notif-opt-in-note"),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.primary,
                    )
                }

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
                                text = strings.progressStep(queue.stepIndex, queue.totalSteps, step.labelFor(locale)),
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
                                    Text(strings.skipStep)
                                }
                                TextButton(
                                    onClick = {
                                        permissionCoordinator.cancelPending()
                                        skipPermissionsSetup()
                                    },
                                    modifier = Modifier.testTag("first-launch-queue-skip-all"),
                                ) {
                                    Text(strings.skipAll)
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
                            locale = locale,
                        )
                    FirstLaunchSelectableRow(
                        capability = capability,
                        checked = checked,
                        badge = badge,
                        enabled = !queue.isActive && !startingQueue,
                        locale = locale,
                        onCheckedChange = { wantChecked ->
                            selectedIds =
                                if (wantChecked) {
                                    (selectedSet + capability.id).toList()
                                } else {
                                    (selectedSet - capability.id).toList()
                                }
                        },
                    )
                    if (capability == FirstLaunchSelectableCapability.MICROPHONE &&
                        permissionHarness == null &&
                        remember(context, refreshTick) { context.microphonePermission() } == RuntimePermissionState.PERMANENTLY_DENIED
                    ) {
                        val settingsUnavailable = stringResource(R.string.dictation_settings_unavailable)
                        TextButton(
                            enabled = !queue.isActive && !startingQueue,
                            onClick = {
                                val request = SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS)
                                val result = permissionCoordinator.launch(request)
                                if (result is SystemPermissionLaunchResult.Failed) {
                                    queueSummaryNoticeZh = settingsUnavailable
                                    queueSummaryNoticeEn = settingsUnavailable
                                }
                            },
                        ) {
                            Text(stringResource(R.string.dictation_open_settings))
                        }
                    }
                }

                if (stackActions) {
                    Column(verticalArrangement = Arrangement.spacedBy(space.xs)) {
                        HermesButton(
                            text = strings.startSelected(selectedSet.size),
                            onClick = {
                                onClearPendingContinueTarget()
                                startAuthorizationQueue()
                            },
                            enabled = selectedSet.isNotEmpty() && !queue.isActive && !startingQueue,
                            modifier = Modifier.fillMaxWidth().testTag("first-launch-start-queue"),
                            maxLines = Int.MAX_VALUE,
                            centerWrappedLabel = true,
                        )
                        HermesButton(
                            text = strings.skipForNow,
                            onClick = {
                                onClearPendingContinueTarget()
                                skipPermissionsSetup()
                            },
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
                            text = strings.skipForNow,
                            onClick = {
                                onClearPendingContinueTarget()
                                skipPermissionsSetup()
                            },
                            style = HermesButtonStyle.Text,
                            modifier = Modifier.testTag("first-launch-skip-permissions"),
                        )
                        HermesButton(
                            text = strings.startSelected(selectedSet.size),
                            onClick = {
                                onClearPendingContinueTarget()
                                startAuthorizationQueue()
                            },
                            enabled = selectedSet.isNotEmpty() && !queue.isActive && !startingQueue,
                            modifier = Modifier.testTag("first-launch-start-queue"),
                        )
                    }
                }
            }

            val queueSummaryNotice =
                if (locale == HermesLocale.ZH_CN) queueSummaryNoticeZh else queueSummaryNoticeEn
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
                        .clickable(role = Role.Button, onClick = onToggleAllDetails)
                        .testTag("first-launch-all-permissions-disclosure")
                        .padding(horizontal = space.xs, vertical = space.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(space.xs),
            ) {
                Text(
                    text = if (showAllDetails) strings.hideDetails else strings.showDetails,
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
                FirstLaunchPermissionsDetailsBlock(
                    snapshot = snapshot,
                    includeUnknownAppSources = includeUnknownAppSources,
                    locale = locale,
                    expandRequestToken = detailsExpandToken,
                    lastHandledExpandToken = lastScrolledExpandToken,
                    onExpandTokenHandled = onExpandTokenHandled,
                )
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
    locale: HermesLocale,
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
                text = capability.titleFor(locale),
                style = MaterialTheme.typography.titleSmall,
                color = scheme.onSurface,
            )
            Text(
                text = capability.summaryFor(locale),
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
    locale: HermesLocale,
    expandRequestToken: Int,
    lastHandledExpandToken: Int,
    onExpandTokenHandled: (Int) -> Unit,
) {
    val space = HermesDesign.dimens.spacing
    val scheme = MaterialTheme.colorScheme
    val strings = remember(locale) { firstLaunchUiStrings(locale) }
    val firstSectionAnchor = remember { BringIntoViewRequester() }
    LaunchedEffect(expandRequestToken) {
        if (expandRequestToken > lastHandledExpandToken) {
            withFrameNanos { }
            firstSectionAnchor.bringIntoView()
            onExpandTokenHandled(expandRequestToken)
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = space.xs).testTag("first-launch-all-permissions-details"),
        verticalArrangement = Arrangement.spacedBy(space.sm),
    ) {
        FirstLaunchPermissionCategory.entries.forEachIndexed { catIndex, category ->
            val entries = FirstLaunchPermissionsCatalog.allEntries.filter { it.category == category }
            Column(verticalArrangement = Arrangement.spacedBy(space.xxs)) {
                if (catIndex == 0) {
                    val anchorEntries = entries.take(1)
                    Column(
                        modifier = Modifier.bringIntoViewRequester(firstSectionAnchor),
                        verticalArrangement = Arrangement.spacedBy(space.xxs),
                    ) {
                        Text(
                            text = strings.categoryHeading(category.titleFor(locale), entries.size),
                            style = MaterialTheme.typography.labelLarge,
                            color = scheme.primary,
                        )
                        anchorEntries.forEach { entry ->
                            FirstLaunchPermissionDetailRow(entry, snapshot, locale)
                        }
                    }
                    entries.drop(1).forEach { entry ->
                        FirstLaunchPermissionDetailRow(entry, snapshot, locale)
                    }
                } else {
                    Text(
                        text = strings.categoryHeading(category.titleFor(locale), entries.size),
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.primary,
                    )
                    entries.forEach { entry ->
                        FirstLaunchPermissionDetailRow(entry, snapshot, locale)
                    }
                }
            }
        }
        Text(
            text = firstLaunchReleaseUpdateNote(locale, includeUnknownAppSources),
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FirstLaunchPermissionDetailRow(
    entry: FirstLaunchPermissionEntry,
    snapshot: FirstLaunchPermissionSnapshot,
    locale: HermesLocale,
) {
    val space = HermesDesign.dimens.spacing
    val scheme = MaterialTheme.colorScheme
    val status = FirstLaunchPermissionsCatalog.evaluateEntryStatus(entry, snapshot)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(space.xs),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = entry.labelFor(locale),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurface,
        )
        Text(
            text = status.labelFor(locale),
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
        )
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
    locale: HermesLocale = HermesLocale.ZH_CN,
): String? {
    val isZh = locale == HermesLocale.ZH_CN
    val allowed = if (isZh) "已开启" else "Allowed"
    val selectedPhotos = if (isZh) "已允许所选图片" else "Selected photos"
    val reviewed = if (isZh) "已处理" else "Reviewed"
    val checking = if (isZh) "检测中" else "Checking"
    val updateNeeded = if (isZh) "需更新" else "Update needed"
    val unavailable = if (isZh) "设备未提供" else "Unavailable"
    return when (capability.kind) {
        FirstLaunchCapabilityKind.RUNTIME ->
            when {
                capability.runtimePermissions.all { snapshot.runtimeGranted[it] == true } -> allowed
                capability == FirstLaunchSelectableCapability.MEDIA &&
                    snapshot.runtimeGranted[Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED] == true &&
                    snapshot.runtimeGranted[Manifest.permission.READ_MEDIA_IMAGES] != true -> selectedPhotos
                capability.id in attemptedIds -> reviewed
                else -> null
            }
        FirstLaunchCapabilityKind.HEALTH_CONNECT ->
            when {
                showHealthLoading && !snapshot.healthLoaded -> checking
                snapshot.healthAvailability == HealthConnectAvailability.ProviderUpdateRequired -> updateNeeded
                snapshot.healthAvailability != HealthConnectAvailability.Available -> unavailable
                snapshot.healthLoaded &&
                    FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames.all { it in snapshot.healthGranted } -> allowed
                capability.id in attemptedIds -> reviewed
                else -> null
            }
        FirstLaunchCapabilityKind.SPECIAL_OS -> {
            val dest = capability.specialDestination
            when {
                dest != null && snapshot.specialStatuses[dest] == SystemPermissionStatus.GRANTED -> allowed
                dest != null && snapshot.specialStatuses[dest] == SystemPermissionStatus.UNAVAILABLE_ON_DEVICE -> unavailable
                capability.id in attemptedIds -> reviewed
                else -> null
            }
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
