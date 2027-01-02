package app.hermes.android

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.location.LocationManager
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.feature.ExperimentalMindfulnessSessionApi
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.WeakHashMap

private const val GRANT_PERMISSION_PROMPT_HISTORY_PREFS = "mobile_grant_perm_prompt_history_v1"

internal enum class RuntimePermissionState {
    GRANTED,
    NOT_REQUESTED,
    DENIED_RETRYABLE,
    PERMANENTLY_DENIED,
    UNAVAILABLE,
}

internal fun classifyRuntimePermissionState(
    granted: Boolean,
    shouldShowRationale: Boolean,
    previouslyRequested: Boolean,
    available: Boolean = true,
): RuntimePermissionState =
    when {
        !available -> RuntimePermissionState.UNAVAILABLE
        granted -> RuntimePermissionState.GRANTED
        shouldShowRationale -> RuntimePermissionState.DENIED_RETRYABLE
        previouslyRequested -> RuntimePermissionState.PERMANENTLY_DENIED
        else -> RuntimePermissionState.NOT_REQUESTED
    }

internal sealed interface GrantPermissionActionKind {
    data object None : GrantPermissionActionKind

    data object RefreshHealth : GrantPermissionActionKind

    data class RequestRuntimePermissions(
        val permissions: List<String>,
    ) : GrantPermissionActionKind

    data class RequestHealthConnectPermissions(
        val permissions: Set<String>,
    ) : GrantPermissionActionKind

    data class OpenSystemSettings(
        val request: SystemPermissionRequest,
    ) : GrantPermissionActionKind

    data object OpenLocationSettings : GrantPermissionActionKind

    data object PickSharedFolder : GrantPermissionActionKind
}

@Immutable
internal data class GrantPermissionItem(
    val id: String,
    val title: String,
    val state: RuntimePermissionState,
    val statusLabel: String,
    val detail: String,
    val actionLabel: String? = null,
    val action: GrantPermissionActionKind = GrantPermissionActionKind.None,
    val fallbackGuidance: String? = null,
    val requiredForSelectedConfig: Boolean = true,
)

@Immutable
internal data class MobileGrantOsPermissionSnapshot(
    val calendarReadGranted: Boolean = false,
    val calendarWriteGranted: Boolean = false,
    val contactsReadGranted: Boolean = false,
    val locationServiceEnabled: Boolean = true,
    val locationCoarseGranted: Boolean = false,
    val locationFineGranted: Boolean = false,
    val postNotificationsGranted: Boolean = false,
    val reminderChannelEnabled: Boolean = true,
    val exactAlarmGranted: Boolean = false,
    val allFilesAccessGranted: Boolean = false,
    val accessibilityServiceEnabled: Boolean = false,
    val healthConnectAvailability: HealthConnectAvailability = HealthConnectAvailability.Unavailable,
    val healthConnectGrantedPermissions: Set<String> = emptySet(),
    val healthConnectPermissionsLoaded: Boolean = false,
    val healthConnectLoadError: String? = null,
    val localHealthSources: LocalHealthSources? = null,
    val healthSourceRefresh: Int? = null,
    val healthSupport: HealthPermissionSupport = HealthPermissionSupport(),
    val rationalePermissions: Set<String> = emptySet(),
    val requestedPermissions: Set<String> = emptySet(),
)

internal fun missingWritableFolderLabels(
    fileRoots: Set<String>,
    persistedReadWriteUris: Set<String>?,
    resources: Resources,
): List<String> {
    if (fileRoots.isEmpty()) return emptyList()
    val roots = fileRoots.sorted()
    val missing =
        if (persistedReadWriteUris == null) {
            roots
        } else {
            roots.filterNot { it in persistedReadWriteUris }
        }
    return missing.map { formatSafFolderLabel(it, resources) }.distinct()
}

internal enum class SafFolderPlaceholderKind {
    INTERNAL_STORAGE,
    AUTHORIZED_DEFAULT,
}

private fun decodeSafFolderCandidate(raw: String): Pair<SafFolderPlaceholderKind?, String> {
    val decoded =
        runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) }
            .getOrDefault(raw)
            .trim()
    if (decoded.isEmpty()) return SafFolderPlaceholderKind.AUTHORIZED_DEFAULT to ""
    val afterTree =
        if (decoded.contains("/tree/")) {
            decoded.substringAfterLast("/tree/").substringBefore("/document/")
        } else {
            decoded
        }
    val trimmedTree = afterTree.trim('/', ' ')
    val afterColon = afterTree.substringAfterLast(':').trim('/', ' ')
    val isPrimaryRootPlaceholder =
        trimmedTree.equals("primary:", ignoreCase = true) ||
            trimmedTree.equals("primary", ignoreCase = true) ||
            (
                afterTree.contains(':') &&
                    afterColon.isEmpty() &&
                    afterTree.substringBeforeLast(':').trim('/', ' ').equals("primary", ignoreCase = true)
            )
    if (isPrimaryRootPlaceholder) {
        return SafFolderPlaceholderKind.INTERNAL_STORAGE to ""
    }
    val candidate =
        when {
            afterColon.isNotEmpty() -> afterColon.substringAfterLast('/')
            afterTree.contains('/') -> afterTree.substringAfterLast('/')
            else -> afterTree
        }.trim()
    return if (candidate.isEmpty()) {
        SafFolderPlaceholderKind.AUTHORIZED_DEFAULT to ""
    } else {
        null to candidate
    }
}

internal fun classifySafFolderPlaceholder(raw: String): SafFolderPlaceholderKind? = decodeSafFolderCandidate(raw).first

internal fun formatSafFolderLabel(
    raw: String,
    resources: Resources,
): String {
    val (placeholder, candidate) = decodeSafFolderCandidate(raw)
    return when (placeholder) {
        SafFolderPlaceholderKind.INTERNAL_STORAGE -> resources.getString(R.string.grants_folder_internal_storage)
        SafFolderPlaceholderKind.AUTHORIZED_DEFAULT -> resources.getString(R.string.grants_folder_authorized_default)
        null -> candidate
    }
}

internal fun persistedSafFolderLabel(raw: String): String {
    val (placeholder, candidate) = decodeSafFolderCandidate(raw)
    return when (placeholder) {
        SafFolderPlaceholderKind.INTERNAL_STORAGE -> "primary"
        SafFolderPlaceholderKind.AUTHORIZED_DEFAULT -> "folder"
        null -> candidate
    }
}

private val safFolderPlaceholderCache = WeakHashMap<Context, MutableMap<Int, Set<String>>>()

private fun knownSafFolderPlaceholders(
    context: Context,
    resId: Int,
): Set<String> {
    val cacheKey = context.applicationContext ?: context
    synchronized(safFolderPlaceholderCache) {
        safFolderPlaceholderCache[cacheKey]?.get(resId)?.let { return it }
    }
    var allResolved = true
    val resolved =
        buildSet {
            HermesLocale.explicitLocales.forEach { loc ->
                val value =
                    runCatching { cacheKey.forHermesLocale(loc).resources.getString(resId) }
                        .getOrNull()
                if (value != null) add(value) else allResolved = false
            }
        }
    return if (allResolved && resolved.isNotEmpty()) {
        synchronized(safFolderPlaceholderCache) {
            val perRes = safFolderPlaceholderCache.getOrPut(cacheKey) { mutableMapOf() }
            perRes.getOrPut(resId) { resolved }
        }
    } else {
        resolved
    }
}

internal fun formatPersistedFolderDisplayLabel(
    treeUri: String,
    storedLabel: String,
    context: Context,
    resources: Resources = context.resources,
): String {
    val placeholderKind =
        classifySafFolderPlaceholder(treeUri)
            ?: return storedLabel.takeIf { it.isNotBlank() } ?: formatSafFolderLabel(treeUri, resources)
    val trimmed = storedLabel.trim()
    val resId =
        if (placeholderKind == SafFolderPlaceholderKind.INTERNAL_STORAGE) {
            R.string.grants_folder_internal_storage
        } else {
            R.string.grants_folder_authorized_default
        }
    val localized = resources.getString(resId)
    val isCanonicalToken =
        trimmed.isEmpty() ||
            (
                placeholderKind == SafFolderPlaceholderKind.INTERNAL_STORAGE &&
                    (trimmed.equals("primary", ignoreCase = true) || trimmed.equals("primary:", ignoreCase = true))
            ) ||
            (
                placeholderKind == SafFolderPlaceholderKind.AUTHORIZED_DEFAULT &&
                    trimmed.equals("folder", ignoreCase = true)
            )
    val isKnownPlaceholder =
        isCanonicalToken ||
            trimmed == localized ||
            trimmed in knownSafFolderPlaceholders(context, resId)
    return if (isKnownPlaceholder) localized else storedLabel
}

internal fun formatLocalHealthSourceLabels(
    sources: List<String>,
    labelResolver: (String) -> String? = { null },
): List<String> =
    sources
        .mapNotNull { pkg ->
            val trimmed = pkg.trim()
            if (trimmed.isEmpty()) {
                null
            } else {
                labelResolver(trimmed)?.trim()?.takeIf(String::isNotEmpty) ?: trimmed
            }
        }.distinct()
        .sorted()

internal data class HealthPermissionSupport(
    val unavailable: Set<String> = emptySet(),
    val unverified: Set<String> = emptySet(),
) {
    fun allows(permission: String): Boolean = permission !in unavailable && permission !in unverified

    fun readable(metric: String): Boolean = HealthConnectPermissionCatalog.requiredReadPermissions(listOf(metric)).all(::allows)

    fun writable(metric: String): Boolean = HealthConnectPermissionCatalog.requiredWritePermissions(listOf(metric)).all(::allows)
}

// Feature availability belongs to this Health Connect provider, not to a particular Android release or Bot.
@OptIn(ExperimentalMindfulnessSessionApi::class)
internal fun readHealthPermissionSupport(featureStatus: (Int) -> Int): HealthPermissionSupport {
    val unavailable = mutableSetOf<String>()
    val unverified = mutableSetOf<String>()

    fun checkFeature(
        feature: Int,
        permissions: Set<String>,
    ) {
        val status =
            try {
                featureStatus(feature)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        when (status) {
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE -> Unit
            HealthConnectFeatures.FEATURE_STATUS_UNAVAILABLE -> unavailable.addAll(permissions)
            else -> unverified.addAll(permissions)
        }
    }

    val catalog = HealthConnectPermissionCatalog
    checkFeature(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE, catalog.requiredReadPermissions(listOf("wrist_temperature")))
    val mindfulness = listOf("mindful_minutes")
    checkFeature(
        HealthConnectFeatures.FEATURE_MINDFULNESS_SESSION,
        catalog.requiredReadPermissions(mindfulness) + catalog.requiredWritePermissions(mindfulness),
    )
    checkFeature(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND, setOf(catalog.backgroundReadPermission))
    checkFeature(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY, setOf(catalog.historyReadPermission))
    return HealthPermissionSupport(unavailable, unverified)
}

internal data class HealthConnectUiProbeState(
    val grantedPermissions: Set<String> = emptySet(),
    val permissionsLoaded: Boolean = false,
    val loadError: String? = null,
    val availability: HealthConnectAvailability = HealthConnectAvailability.Unavailable,
    val support: HealthPermissionSupport = HealthPermissionSupport(),
)

/** Checking overview readiness must not read any health records. */
internal suspend fun readHealthConnectUiState(
    sdkStatusProvider: () -> Int,
    featureStatus: (Int) -> Int = { -1 },
    grantedPermissionsProvider: suspend () -> Set<String>,
): HealthConnectUiProbeState {
    val availability =
        try {
            when (sdkStatusProvider()) {
                HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.Available
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthConnectAvailability.ProviderUpdateRequired
                else -> HealthConnectAvailability.Unavailable
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return HealthConnectUiProbeState(loadError = "无法检测 Health Connect 状态，请稍后重试或前往系统设置查看。")
        }
    if (availability != HealthConnectAvailability.Available) {
        return HealthConnectUiProbeState(permissionsLoaded = true, availability = availability)
    }
    return try {
        HealthConnectUiProbeState(
            grantedPermissions = grantedPermissionsProvider(),
            permissionsLoaded = true,
            availability = availability,
            support = readHealthPermissionSupport(featureStatus),
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HealthConnectUiProbeState(availability = availability, loadError = "读取 Health Connect 权限状态失败，请返回重试或前往 Health Connect 查看。")
    }
}

internal suspend fun probeHealthConnectState(context: Context): HealthConnectUiProbeState =
    withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val client by lazy { HealthConnectClient.getOrCreate(app) }
        readHealthConnectUiState(
            sdkStatusProvider = { HealthConnectClient.getSdkStatus(app) },
            featureStatus = { client.features.getFeatureStatus(it) },
            grantedPermissionsProvider = { client.permissionController.getGrantedPermissions() },
        )
    }

internal data class LocalHealthSources(
    val metrics: Set<String>,
    val labels: List<String> = emptyList(),
    val failed: Boolean = false,
)

internal suspend fun readLocalHealthSources(
    readableMetrics: Set<String>,
    localSourcesProvider: suspend (Set<String>) -> List<String>,
    accessStillValid: suspend () -> Boolean = { true },
    labelResolver: (String) -> String? = { null },
): LocalHealthSources {
    if (readableMetrics.isEmpty()) return LocalHealthSources(emptySet())
    return try {
        val labels = formatLocalHealthSourceLabels(localSourcesProvider(readableMetrics), labelResolver)
        // Resolving application labels can itself take time. Recheck after the last lookup.
        check(accessStillValid())
        LocalHealthSources(readableMetrics, labels)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        LocalHealthSources(readableMetrics, failed = true)
    }
}

private fun MobileGrantOsPermissionSnapshot.readableMetrics(selected: Set<String>): Set<String> =
    selected.filterTo(mutableSetOf()) {
        it in ANDROID_HEALTH_CONNECT_METRICS &&
            healthSupport.readable(it) &&
            HealthConnectPermissionCatalog.hasReadPermissionForMetric(it, healthConnectGrantedPermissions)
    }

/** Only an open read editor may look up record sources. Keep these labels off the grant and wire. */
@Composable
internal fun rememberHealthSourceSnapshot(
    snapshot: MobileGrantOsPermissionSnapshot,
    selected: Set<String>,
): MobileGrantOsPermissionSnapshot {
    val revision = snapshot.healthSourceRefresh ?: return snapshot
    if (!snapshot.healthConnectPermissionsLoaded ||
        snapshot.healthConnectAvailability != HealthConnectAvailability.Available
    ) {
        return snapshot
    }
    val readable = snapshot.readableMetrics(selected)
    if (readable.isEmpty()) return snapshot
    val app = LocalContext.current.applicationContext
    var sources by remember(app, revision, selected, readable) { mutableStateOf<LocalHealthSources?>(null) }
    LaunchedEffect(app, revision, selected, readable) {
        sources =
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                val backend = AndroidHealthConnectBackend(app)
                readLocalHealthSources(
                    readableMetrics = readable,
                    localSourcesProvider = { metrics ->
                        readLocalConnectedHealthSources(backend, metrics, checkActive = job::ensureActive)
                    },
                    accessStillValid = {
                        job.ensureActive()
                        val current = backend.grantedPermissions()
                        val required = HealthConnectPermissionCatalog.requiredReadPermissions(readable)
                        required.all { it !in snapshot.healthConnectGrantedPermissions || it in current }
                    },
                    labelResolver = { pkg ->
                        runCatching {
                            val pm = app.packageManager
                            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                        }.getOrNull()
                    },
                )
            }
    }
    return snapshot.copy(localHealthSources = sources)
}

internal fun evaluateCapabilityPermissionItems(
    capability: MobileCapability,
    selectedOperations: Set<MobileOperationType>,
    dataScope: MobileDataScope,
    allowBackground: Boolean,
    snapshot: MobileGrantOsPermissionSnapshot,
    availableFolderRootsCount: Int = 0,
    selectedFolderWritable: Boolean = true,
    nonWritableFolderLabels: List<String> = emptyList(),
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
    allFilesAccessAllowed: Boolean = true,
): List<GrantPermissionItem> {
    val res = context.forHermesLocale(locale).resources
    return when (capability) {
        MobileCapability.CALENDAR -> evaluateCalendarPermissions(selectedOperations, snapshot, locale, res)
        MobileCapability.CONTACTS -> evaluateContactsPermissions(selectedOperations, snapshot, locale, res)
        MobileCapability.LOCATION -> evaluateLocationPermissions(dataScope, snapshot, locale, res)
        MobileCapability.REMINDERS -> evaluateRemindersPermissions(snapshot, locale, res)
        MobileCapability.HEALTH -> evaluateHealthPermissions(selectedOperations, dataScope, allowBackground, snapshot, locale, res)
        MobileCapability.FILES ->
            evaluateFilesPermissions(
                selectedOperations = selectedOperations,
                dataScope = dataScope,
                snapshot = snapshot,
                availableFolderRootsCount = availableFolderRootsCount,
                selectedFolderWritable = selectedFolderWritable,
                nonWritableFolderLabels = nonWritableFolderLabels,
                locale = locale,
                res = res,
                allFilesAccessAllowed = allFilesAccessAllowed,
            )
        MobileCapability.DEVICE_EXECUTION -> evaluateScreenControlPermissions(snapshot, res)
        MobileCapability.NOTIFICATIONS -> emptyList()
    }
}

private fun evaluateScreenControlPermissions(
    snapshot: MobileGrantOsPermissionSnapshot,
    res: Resources,
): List<GrantPermissionItem> {
    val granted = snapshot.accessibilityServiceEnabled
    val state = if (granted) RuntimePermissionState.GRANTED else RuntimePermissionState.DENIED_RETRYABLE
    return listOf(
        GrantPermissionItem(
            id = "screen.accessibility",
            title = res.getString(R.string.grants_screen_accessibility_title),
            state = state,
            statusLabel =
                res.getString(
                    if (granted) {
                        R.string.grants_screen_accessibility_status_enabled
                    } else {
                        R.string.grants_screen_accessibility_status_disabled
                    },
                ),
            detail =
                res.getString(
                    if (granted) {
                        R.string.grants_screen_accessibility_detail_enabled
                    } else {
                        R.string.grants_screen_accessibility_detail_disabled
                    },
                ),
            actionLabel = if (granted) null else res.getString(R.string.grants_screen_accessibility_action),
            action =
                if (granted) {
                    GrantPermissionActionKind.None
                } else {
                    GrantPermissionActionKind.OpenSystemSettings(
                        SystemPermissionRequest(SystemPermissionDestination.ACCESSIBILITY),
                    )
                },
        ),
    )
}

private fun evaluateCalendarPermissions(
    selectedOperations: Set<MobileOperationType>,
    snapshot: MobileGrantOsPermissionSnapshot,
    locale: HermesLocale = HermesLocale.ZH_CN,
    res: Resources,
): List<GrantPermissionItem> =
    buildList {
        val labels = MobileGrantPolicyLabels(locale, res)
        val readState =
            classifyRuntimePermissionState(
                granted = snapshot.calendarReadGranted,
                shouldShowRationale = Manifest.permission.READ_CALENDAR in snapshot.rationalePermissions,
                previouslyRequested = Manifest.permission.READ_CALENDAR in snapshot.requestedPermissions,
            )
        add(
            GrantPermissionItem(
                id = "calendar.read",
                title = labels.calendarReadTitle,
                state = readState,
                statusLabel = runtimeStatusLabel(readState, locale, res),
                detail = labels.calendarReadDetail(readState),
                actionLabel = labels.calendarReadAction(readState),
                action =
                    when (readState) {
                        RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                        RuntimePermissionState.PERMANENTLY_DENIED ->
                            GrantPermissionActionKind.OpenSystemSettings(
                                SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                            )
                        else ->
                            GrantPermissionActionKind.RequestRuntimePermissions(
                                listOf(Manifest.permission.READ_CALENDAR),
                            )
                    },
                fallbackGuidance =
                    if (readState == RuntimePermissionState.GRANTED) {
                        null
                    } else {
                        labels.calendarReadFallback
                    },
            ),
        )

        if (selectedOperations.any { it.isMutating }) {
            val writeGranted = snapshot.calendarReadGranted && snapshot.calendarWriteGranted
            val writeRationale =
                Manifest.permission.WRITE_CALENDAR in snapshot.rationalePermissions ||
                    (!snapshot.calendarReadGranted && Manifest.permission.READ_CALENDAR in snapshot.rationalePermissions)
            val writeRequested = Manifest.permission.WRITE_CALENDAR in snapshot.requestedPermissions
            val writeState =
                classifyRuntimePermissionState(
                    granted = writeGranted,
                    shouldShowRationale = writeRationale,
                    previouslyRequested = writeRequested,
                )
            add(
                GrantPermissionItem(
                    id = "calendar.write",
                    title = labels.calendarWriteTitle,
                    state = writeState,
                    statusLabel = runtimeStatusLabel(writeState, locale, res),
                    detail = labels.calendarWriteDetail(writeState),
                    actionLabel = labels.calendarWriteAction(writeState),
                    action =
                        when (writeState) {
                            RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                            RuntimePermissionState.PERMANENTLY_DENIED ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                                )
                            else ->
                                GrantPermissionActionKind.RequestRuntimePermissions(
                                    listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
                                )
                        },
                    fallbackGuidance =
                        if (writeState == RuntimePermissionState.GRANTED) {
                            null
                        } else {
                            labels.calendarWriteFallback
                        },
                ),
            )
        }
    }

private fun evaluateContactsPermissions(
    selectedOperations: Set<MobileOperationType>,
    snapshot: MobileGrantOsPermissionSnapshot,
    locale: HermesLocale,
    res: Resources,
): List<GrantPermissionItem> {
    if (selectedOperations.isEmpty()) return emptyList()
    val state =
        classifyRuntimePermissionState(
            granted = snapshot.contactsReadGranted,
            shouldShowRationale = Manifest.permission.READ_CONTACTS in snapshot.rationalePermissions,
            previouslyRequested = Manifest.permission.READ_CONTACTS in snapshot.requestedPermissions,
        )
    return listOf(
        GrantPermissionItem(
            id = "contacts.read",
            title = res.getString(R.string.grants_contacts_read_title),
            state = state,
            statusLabel = runtimeStatusLabel(state, locale, res),
            detail =
                res.getString(
                    when (state) {
                        RuntimePermissionState.GRANTED -> R.string.grants_contacts_read_detail_granted
                        RuntimePermissionState.PERMANENTLY_DENIED -> R.string.grants_contacts_read_detail_perm_denied
                        RuntimePermissionState.DENIED_RETRYABLE -> R.string.grants_contacts_read_detail_retryable
                        else -> R.string.grants_contacts_read_detail_default
                    },
                ),
            actionLabel =
                when (state) {
                    RuntimePermissionState.GRANTED -> null
                    RuntimePermissionState.PERMANENTLY_DENIED ->
                        res.getString(R.string.grants_contacts_read_action_settings)
                    RuntimePermissionState.DENIED_RETRYABLE ->
                        res.getString(R.string.grants_contacts_read_action_retryable)
                    else -> res.getString(R.string.grants_contacts_read_action_default)
                },
            action =
                when (state) {
                    RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                    RuntimePermissionState.PERMANENTLY_DENIED ->
                        GrantPermissionActionKind.OpenSystemSettings(
                            SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                        )
                    else ->
                        GrantPermissionActionKind.RequestRuntimePermissions(
                            listOf(Manifest.permission.READ_CONTACTS),
                        )
                },
            fallbackGuidance =
                if (state == RuntimePermissionState.GRANTED) {
                    null
                } else {
                    res.getString(R.string.grants_contacts_read_fallback)
                },
        ),
    )
}

private fun evaluateLocationPermissions(
    dataScope: MobileDataScope,
    snapshot: MobileGrantOsPermissionSnapshot,
    locale: HermesLocale,
    res: Resources,
): List<GrantPermissionItem> =
    buildList {
        if (!snapshot.locationServiceEnabled) {
            add(
                GrantPermissionItem(
                    id = "location.source",
                    title = res.getString(R.string.grants_location_source_title),
                    state = RuntimePermissionState.UNAVAILABLE,
                    statusLabel = res.getString(R.string.grants_location_source_status_off),
                    detail = res.getString(R.string.grants_location_source_detail_off),
                    actionLabel = res.getString(R.string.grants_location_source_action),
                    action = GrantPermissionActionKind.OpenLocationSettings,
                    fallbackGuidance = res.getString(R.string.grants_location_source_fallback),
                ),
            )
        }
        val wantPrecise = dataScope.locationPrecision == LocationScopePrecision.PRECISE
        if (wantPrecise) {
            val partialCoarseOnly = !snapshot.locationFineGranted && snapshot.locationCoarseGranted
            val state =
                classifyRuntimePermissionState(
                    granted = snapshot.locationFineGranted,
                    shouldShowRationale = Manifest.permission.ACCESS_FINE_LOCATION in snapshot.rationalePermissions,
                    previouslyRequested = Manifest.permission.ACCESS_FINE_LOCATION in snapshot.requestedPermissions,
                )
            add(
                GrantPermissionItem(
                    id = "location.access",
                    title = res.getString(R.string.grants_location_precise_title),
                    state = state,
                    statusLabel =
                        if (partialCoarseOnly) {
                            res.getString(R.string.grants_location_precise_status_partial)
                        } else {
                            runtimeStatusLabel(state, locale, res)
                        },
                    detail =
                        res.getString(
                            when {
                                state == RuntimePermissionState.GRANTED ->
                                    R.string.grants_location_precise_detail_granted
                                partialCoarseOnly && state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                    R.string.grants_location_precise_detail_partial_perm_denied
                                partialCoarseOnly ->
                                    R.string.grants_location_precise_detail_partial
                                state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                    R.string.grants_location_precise_detail_perm_denied
                                state == RuntimePermissionState.DENIED_RETRYABLE ->
                                    R.string.grants_location_precise_detail_retryable
                                else ->
                                    R.string.grants_location_precise_detail_default
                            },
                        ),
                    actionLabel =
                        when (state) {
                            RuntimePermissionState.GRANTED -> null
                            RuntimePermissionState.PERMANENTLY_DENIED ->
                                res.getString(R.string.grants_location_precise_action_settings)
                            RuntimePermissionState.DENIED_RETRYABLE ->
                                res.getString(R.string.grants_location_precise_action_retryable)
                            else -> res.getString(R.string.grants_location_precise_action_default)
                        },
                    action =
                        when (state) {
                            RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                            RuntimePermissionState.PERMANENTLY_DENIED ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                                )
                            else ->
                                GrantPermissionActionKind.RequestRuntimePermissions(
                                    listOf(
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                    ),
                                )
                        },
                    fallbackGuidance =
                        if (state == RuntimePermissionState.GRANTED) {
                            null
                        } else {
                            res.getString(R.string.grants_location_precise_fallback)
                        },
                ),
            )
        } else {
            val coarseGranted = snapshot.locationCoarseGranted || snapshot.locationFineGranted
            val state =
                classifyRuntimePermissionState(
                    granted = coarseGranted,
                    shouldShowRationale = Manifest.permission.ACCESS_COARSE_LOCATION in snapshot.rationalePermissions,
                    previouslyRequested = Manifest.permission.ACCESS_COARSE_LOCATION in snapshot.requestedPermissions,
                )
            add(
                GrantPermissionItem(
                    id = "location.access",
                    title = res.getString(R.string.grants_location_coarse_title),
                    state = state,
                    statusLabel = runtimeStatusLabel(state, locale, res),
                    detail =
                        res.getString(
                            when (state) {
                                RuntimePermissionState.GRANTED -> R.string.grants_location_coarse_detail_granted
                                RuntimePermissionState.PERMANENTLY_DENIED ->
                                    R.string.grants_location_coarse_detail_perm_denied
                                RuntimePermissionState.DENIED_RETRYABLE ->
                                    R.string.grants_location_coarse_detail_retryable
                                else -> R.string.grants_location_coarse_detail_default
                            },
                        ),
                    actionLabel =
                        when (state) {
                            RuntimePermissionState.GRANTED -> null
                            RuntimePermissionState.PERMANENTLY_DENIED ->
                                res.getString(R.string.grants_location_coarse_action_settings)
                            RuntimePermissionState.DENIED_RETRYABLE ->
                                res.getString(R.string.grants_location_coarse_action_retryable)
                            else -> res.getString(R.string.grants_location_coarse_action_default)
                        },
                    action =
                        when (state) {
                            RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                            RuntimePermissionState.PERMANENTLY_DENIED ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                                )
                            else ->
                                GrantPermissionActionKind.RequestRuntimePermissions(
                                    listOf(Manifest.permission.ACCESS_COARSE_LOCATION),
                                )
                        },
                    fallbackGuidance =
                        if (state == RuntimePermissionState.GRANTED) {
                            null
                        } else {
                            res.getString(R.string.grants_location_coarse_fallback)
                        },
                ),
            )
        }
    }

private fun evaluateRemindersPermissions(
    snapshot: MobileGrantOsPermissionSnapshot,
    locale: HermesLocale,
    res: Resources,
): List<GrantPermissionItem> =
    buildList {
        val channelBlocked = snapshot.postNotificationsGranted && !snapshot.reminderChannelEnabled
        val notifState =
            if (channelBlocked) {
                RuntimePermissionState.PERMANENTLY_DENIED
            } else {
                classifyRuntimePermissionState(
                    granted = snapshot.postNotificationsGranted && snapshot.reminderChannelEnabled,
                    shouldShowRationale = Manifest.permission.POST_NOTIFICATIONS in snapshot.rationalePermissions,
                    previouslyRequested = Manifest.permission.POST_NOTIFICATIONS in snapshot.requestedPermissions,
                )
            }
        add(
            GrantPermissionItem(
                id = "reminders.notifications",
                title = res.getString(R.string.grants_reminders_notifications_title),
                state = notifState,
                statusLabel =
                    if (channelBlocked) {
                        res.getString(R.string.grants_reminders_notifications_status_channel_blocked)
                    } else {
                        runtimeStatusLabel(notifState, locale, res)
                    },
                detail =
                    res.getString(
                        when {
                            notifState == RuntimePermissionState.GRANTED ->
                                R.string.grants_reminders_notifications_detail_granted
                            channelBlocked ->
                                R.string.grants_reminders_notifications_detail_channel_blocked
                            notifState == RuntimePermissionState.PERMANENTLY_DENIED ->
                                R.string.grants_reminders_notifications_detail_perm_denied
                            notifState == RuntimePermissionState.DENIED_RETRYABLE ->
                                R.string.grants_reminders_notifications_detail_retryable
                            else ->
                                R.string.grants_reminders_notifications_detail_default
                        },
                    ),
                actionLabel =
                    when {
                        notifState == RuntimePermissionState.GRANTED -> null
                        channelBlocked -> res.getString(R.string.grants_reminders_notifications_action_channel)
                        notifState == RuntimePermissionState.PERMANENTLY_DENIED ->
                            res.getString(R.string.grants_reminders_notifications_action_settings)
                        notifState == RuntimePermissionState.DENIED_RETRYABLE ->
                            res.getString(R.string.grants_reminders_notifications_action_retryable)
                        else -> res.getString(R.string.grants_reminders_notifications_action_default)
                    },
                action =
                    when {
                        notifState == RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                        channelBlocked ->
                            GrantPermissionActionKind.OpenSystemSettings(
                                SystemPermissionRequest(
                                    destination = SystemPermissionDestination.NOTIFICATION_CHANNEL,
                                    channelId = MOBILE_REMINDER_CHANNEL,
                                ),
                            )
                        notifState == RuntimePermissionState.PERMANENTLY_DENIED ->
                            GrantPermissionActionKind.OpenSystemSettings(
                                SystemPermissionRequest(SystemPermissionDestination.APP_NOTIFICATIONS),
                            )
                        else ->
                            GrantPermissionActionKind.RequestRuntimePermissions(
                                listOf(Manifest.permission.POST_NOTIFICATIONS),
                            )
                    },
                fallbackGuidance =
                    if (notifState == RuntimePermissionState.GRANTED) {
                        null
                    } else {
                        res.getString(R.string.grants_reminders_notifications_fallback)
                    },
            ),
        )

        val alarmState =
            if (snapshot.exactAlarmGranted) {
                RuntimePermissionState.GRANTED
            } else {
                RuntimePermissionState.DENIED_RETRYABLE
            }
        add(
            GrantPermissionItem(
                id = "reminders.exact_alarm",
                title = res.getString(R.string.grants_reminders_exact_alarm_title),
                state = alarmState,
                statusLabel =
                    res.getString(
                        if (snapshot.exactAlarmGranted) {
                            R.string.grants_reminders_exact_alarm_status_granted
                        } else {
                            R.string.grants_reminders_exact_alarm_status_disabled
                        },
                    ),
                detail =
                    res.getString(
                        if (snapshot.exactAlarmGranted) {
                            R.string.grants_reminders_exact_alarm_detail_granted
                        } else {
                            R.string.grants_reminders_exact_alarm_detail_disabled
                        },
                    ),
                actionLabel =
                    if (snapshot.exactAlarmGranted) {
                        null
                    } else {
                        res.getString(R.string.grants_reminders_exact_alarm_action)
                    },
                action =
                    if (snapshot.exactAlarmGranted) {
                        GrantPermissionActionKind.None
                    } else {
                        GrantPermissionActionKind.OpenSystemSettings(
                            SystemPermissionRequest(SystemPermissionDestination.EXACT_ALARM),
                        )
                    },
                fallbackGuidance =
                    if (snapshot.exactAlarmGranted) {
                        null
                    } else {
                        res.getString(R.string.grants_reminders_exact_alarm_fallback)
                    },
            ),
        )
    }

private fun MobileGrantOsPermissionSnapshot.healthCheckError(
    locale: HermesLocale,
    res: Resources,
): String? {
    val failure = healthConnectLoadError ?: return null
    if (locale == HermesLocale.ZH_CN) return failure
    val sdk = healthConnectAvailability != HealthConnectAvailability.Available
    val resId = if (sdk) R.string.grants_health_check_sdk_error else R.string.grants_health_check_perms_error
    return res.getString(resId)
}

// Retained solely for locked ProjectIntroduction.kt. Do not call from unlocked files.
internal fun HermesLocale.healthText(
    zh: String,
    en: String,
    ar: String,
): String =
    when (this) {
        HermesLocale.ZH_CN -> zh
        HermesLocale.AR -> ar
        else -> en
    }

internal data class HealthBackgroundOption(
    val detail: String,
    val canEnable: Boolean = true,
) {
    // Null inherits the untouched grant. Keep it revocable, but don't transfer it to a new operation.
    fun choice(
        requested: Boolean?,
        originalScope: Boolean,
    ): Boolean? = if (!canEnable && (requested == true || !originalScope)) false else requested
}

internal fun healthBackgroundOption(
    operations: Set<MobileOperationType>,
    snapshot: MobileGrantOsPermissionSnapshot,
    locale: HermesLocale,
    context: Context,
): HealthBackgroundOption {
    val res = context.forHermesLocale(locale).resources
    val read = MobileOperationType.READ in operations
    val write = MobileOperationType.CREATE in operations
    val permission = HealthConnectPermissionCatalog.backgroundReadPermission
    val support = snapshot.healthSupport
    return when {
        !read && !write ->
            HealthBackgroundOption(
                res.getString(R.string.grants_health_bg_choose_action),
                canEnable = false,
            )
        snapshot.healthConnectLoadError != null ->
            HealthBackgroundOption(res.getString(R.string.grants_health_bg_check_error))
        !snapshot.healthConnectPermissionsLoaded &&
            (snapshot.healthSourceRefresh != null || snapshot.healthConnectAvailability == HealthConnectAvailability.Available) ->
            HealthBackgroundOption(res.getString(R.string.grants_health_bg_checking))
        snapshot.healthConnectAvailability != HealthConnectAvailability.Available ->
            HealthBackgroundOption(
                res.getString(R.string.grants_health_bg_unavailable),
                canEnable = false,
            )
        !read ->
            HealthBackgroundOption(res.getString(R.string.grants_health_bg_write_only))
        permission in support.unavailable ->
            if (write) {
                HealthBackgroundOption(res.getString(R.string.grants_health_bg_write_and_fg_read))
            } else {
                HealthBackgroundOption(
                    res.getString(R.string.grants_health_bg_fg_read_only),
                    canEnable = false,
                )
            }
        permission in support.unverified ->
            HealthBackgroundOption(res.getString(R.string.grants_health_bg_unverified))
        permission !in snapshot.healthConnectGrantedPermissions ->
            HealthBackgroundOption(res.getString(R.string.grants_health_bg_needs_permission))
        else ->
            HealthBackgroundOption(res.getString(R.string.grants_health_bg_permitted_only))
    }
}

private fun healthSourceItem(
    selected: Set<String>,
    snapshot: MobileGrantOsPermissionSnapshot,
    locale: HermesLocale,
    res: Resources,
): GrantPermissionItem {
    val readable = snapshot.readableMetrics(selected)
    val sources = snapshot.localHealthSources?.takeIf { it.metrics == readable }
    val checking = res.getString(R.string.grants_health_status_checking)
    val failed = res.getString(R.string.grants_health_status_check_failed)
    val retry = res.getString(R.string.grants_health_source_retry)
    val partial = readable.size < selected.size
    val (status, detail) =
        when {
            snapshot.healthConnectLoadError != null ->
                failed to (snapshot.healthCheckError(locale, res) ?: retry)
            selected.isEmpty() ->
                res.getString(R.string.grants_health_source_no_metrics) to
                    res.getString(R.string.grants_health_source_no_metrics_detail)
            !snapshot.healthConnectPermissionsLoaded ->
                checking to res.getString(R.string.grants_health_source_checking_read)
            selected.none(snapshot.healthSupport::readable) ->
                res.getString(R.string.grants_health_source_cannot_read) to
                    res.getString(R.string.grants_health_source_check_support)
            readable.isEmpty() ->
                res.getString(R.string.grants_health_source_no_read) to
                    res.getString(R.string.grants_health_source_allow_read_first)
            sources == null ->
                checking to res.getString(R.string.grants_health_source_checking_records)
            sources.failed -> failed to retry
            else -> {
                val count = sources.labels.size
                val visible = "${readable.size}/${selected.size}"
                val status =
                    when {
                        partial -> res.getString(R.string.grants_health_source_partial)
                        count == 0 -> res.getString(R.string.grants_health_source_no_records)
                        else -> res.getQuantityString(R.plurals.grants_health_sources_count, count, count)
                    }
                val scope =
                    if (partial) {
                        res.getString(R.string.grants_health_source_partial_scope, visible)
                    } else {
                        ""
                    }
                val records =
                    if (count == 0) {
                        res.getString(R.string.grants_health_source_no_records_detail)
                    } else {
                        val sep = res.getString(R.string.grants_list_pair, "", "")
                        val names =
                            sources.labels.joinToString(sep) { label ->
                                if (locale == HermesLocale.AR) "\u2068$label\u2069" else label
                            }
                        res.getString(R.string.grants_health_source_records_detail, names)
                    }
                val combined =
                    if (scope.isEmpty()) {
                        records
                    } else {
                        res.getString(R.string.grants_health_source_scope_join, scope, records)
                    }
                status to combined
            }
        }
    val hasSources =
        !partial &&
            selected.isNotEmpty() &&
            snapshot.healthConnectPermissionsLoaded &&
            snapshot.healthConnectLoadError == null &&
            sources != null &&
            !sources.failed &&
            sources.labels.isNotEmpty()
    return GrantPermissionItem(
        id = "health.connected_apps",
        title = res.getString(R.string.grants_health_source_title),
        state = if (hasSources) RuntimePermissionState.GRANTED else RuntimePermissionState.NOT_REQUESTED,
        statusLabel = status,
        detail = detail,
        actionLabel = res.getString(R.string.grants_health_source_action),
        action =
            GrantPermissionActionKind.OpenSystemSettings(
                SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_CONNECTED_APPS),
            ),
        requiredForSelectedConfig = false,
    )
}

private fun healthSupportItems(
    requested: Set<String>,
    optional: Set<String>,
    support: HealthPermissionSupport,
    locale: HermesLocale,
    res: Resources,
): List<GrantPermissionItem> =
    buildList {
        val sep = res.getString(R.string.grants_list_pair, "", "")
        val all = requested + optional
        for (pending in listOf(false, true)) {
            val affected = all.intersect(if (pending) support.unverified else support.unavailable)
            if (affected.isEmpty()) continue
            val labels =
                FirstLaunchPermissionsCatalog.healthConnectEntries
                    .filter { it.permissionName in affected }
                    .joinToString(sep) { locale.isolateTitle(it.labelFor(locale)) }
            val partial = requested.any(support::allows)
            add(
                GrantPermissionItem(
                    id = if (pending) "health.unverified" else "health.unavailable",
                    title = labels,
                    state = if (pending) RuntimePermissionState.NOT_REQUESTED else RuntimePermissionState.UNAVAILABLE,
                    statusLabel =
                        when {
                            pending -> res.getString(R.string.grants_health_support_unverified_status)
                            partial -> res.getString(R.string.grants_health_support_partial_status)
                            else -> res.getString(R.string.grants_health_support_unavailable_status)
                        },
                    detail =
                        if (pending) {
                            res.getString(R.string.grants_health_support_unverified_detail)
                        } else {
                            res.getString(R.string.grants_health_support_unavailable_detail)
                        },
                    actionLabel =
                        if (!pending) {
                            null
                        } else {
                            res.getString(R.string.grants_health_action_check_again)
                        },
                    action = if (pending) GrantPermissionActionKind.RefreshHealth else GrantPermissionActionKind.None,
                    requiredForSelectedConfig = affected.any { it in requested },
                ),
            )
        }
    }

private fun evaluateHealthPermissions(
    selectedOperations: Set<MobileOperationType>,
    dataScope: MobileDataScope,
    allowBackground: Boolean,
    snapshot: MobileGrantOsPermissionSnapshot,
    locale: HermesLocale,
    res: Resources,
): List<GrantPermissionItem> {
    val failed = res.getString(R.string.grants_health_status_check_failed)
    // A live probe starts with no provider status. Never turn that initial state into an unsupported-device warning.
    val awaitingProbe = snapshot.healthSourceRefresh != null && !snapshot.healthConnectPermissionsLoaded
    when {
        !awaitingProbe && snapshot.healthConnectAvailability == HealthConnectAvailability.Unavailable ->
            return listOf(
                GrantPermissionItem(
                    id = "health.sdk",
                    title = res.getString(R.string.grants_health_sdk_title),
                    state = RuntimePermissionState.UNAVAILABLE,
                    statusLabel =
                        if (snapshot.healthConnectLoadError != null) {
                            failed
                        } else {
                            res.getString(R.string.grants_health_sdk_unavailable_status)
                        },
                    detail =
                        snapshot.healthCheckError(locale, res)
                            ?: res.getString(R.string.grants_health_sdk_unavailable_detail),
                    actionLabel = null,
                    action = GrantPermissionActionKind.None,
                    fallbackGuidance = res.getString(R.string.grants_health_sdk_unavailable_fallback),
                ),
            )
        !awaitingProbe && snapshot.healthConnectAvailability == HealthConnectAvailability.ProviderUpdateRequired ->
            return listOf(
                GrantPermissionItem(
                    id = "health.sdk",
                    title = res.getString(R.string.grants_health_sdk_title),
                    state = RuntimePermissionState.UNAVAILABLE,
                    statusLabel = res.getString(R.string.grants_health_sdk_update_status),
                    detail =
                        snapshot.healthCheckError(locale, res)
                            ?: res.getString(R.string.grants_health_sdk_update_detail),
                    actionLabel = res.getString(R.string.grants_health_sdk_update_action),
                    action =
                        GrantPermissionActionKind.OpenSystemSettings(
                            SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                        ),
                    fallbackGuidance = res.getString(R.string.grants_health_sdk_update_fallback),
                ),
            )
    }

    return buildList {
        val wantRead = MobileOperationType.READ in selectedOperations
        val wantWrite = MobileOperationType.CREATE in selectedOperations
        val read = dataScope.healthReadMetrics.intersect(ANDROID_HEALTH_CONNECT_METRICS)
        val write = dataScope.healthWriteMetrics.intersect(UPSTREAM_HEALTH_WRITE_METRICS)
        if (!snapshot.healthConnectPermissionsLoaded) {
            val error = snapshot.healthCheckError(locale, res)
            add(
                GrantPermissionItem(
                    id = if (wantRead) "health.read" else "health.write",
                    title = "Health Connect",
                    state = RuntimePermissionState.NOT_REQUESTED,
                    statusLabel =
                        if (error == null) {
                            res.getString(R.string.grants_health_status_checking)
                        } else {
                            failed
                        },
                    detail = error ?: res.getString(R.string.grants_health_checking_detail),
                    actionLabel =
                        if (error == null) {
                            null
                        } else {
                            res.getString(R.string.grants_health_action_check_again)
                        },
                    action = if (error == null) GrantPermissionActionKind.None else GrantPermissionActionKind.RefreshHealth,
                ),
            )
            add(healthSourceItem(if (wantRead) read else emptySet(), snapshot, locale, res))
            return@buildList
        }
        val support = snapshot.healthSupport
        val selectedRead = read.filterTo(mutableSetOf(), support::readable)
        val selectedWrite = write.filterTo(mutableSetOf(), support::writable)
        val requested =
            buildSet {
                if (wantRead) addAll(HealthConnectPermissionCatalog.requiredReadPermissions(read))
                if (wantWrite) addAll(HealthConnectPermissionCatalog.requiredWritePermissions(write))
                if (wantRead && allowBackground) add(HealthConnectPermissionCatalog.backgroundReadPermission)
            }
        val optional = if (wantRead) setOf(HealthConnectPermissionCatalog.historyReadPermission) else emptySet()

        if (wantRead && selectedRead.isNotEmpty()) {
            val baselineRead = HealthConnectPermissionCatalog.missingReadPermissions(selectedRead, emptySet())
            val missingRead = HealthConnectPermissionCatalog.missingReadPermissions(selectedRead, snapshot.healthConnectGrantedPermissions)
            val totalRead = baselineRead.size.coerceAtLeast(missingRead.size)
            val grantedCount = (totalRead - missingRead.size).coerceAtLeast(0)
            val allGranted = missingRead.isEmpty() && baselineRead.isNotEmpty()
            val previouslyAsked = missingRead.isNotEmpty() && missingRead.all { it in snapshot.requestedPermissions }
            val state =
                when {
                    allGranted -> RuntimePermissionState.GRANTED
                    previouslyAsked -> RuntimePermissionState.PERMANENTLY_DENIED
                    else -> RuntimePermissionState.NOT_REQUESTED
                }
            add(
                GrantPermissionItem(
                    id = "health.read",
                    title =
                        res.getQuantityString(
                            R.plurals.grants_health_read_title,
                            selectedRead.size,
                            selectedRead.size,
                        ),
                    state = state,
                    statusLabel =
                        when {
                            allGranted && selectedRead.size < read.size ->
                                res.getString(R.string.grants_health_read_status_available_granted)
                            allGranted ->
                                res.getString(R.string.grants_health_read_status_all_granted)
                            else ->
                                res.getString(R.string.grants_health_read_status_progress, grantedCount, totalRead)
                        },
                    detail =
                        when {
                            allGranted -> res.getString(R.string.grants_health_read_detail_all_granted)
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                res.getQuantityString(
                                    R.plurals.grants_health_read_detail_perm_denied,
                                    missingRead.size,
                                    missingRead.size,
                                )
                            else ->
                                res.getQuantityString(
                                    R.plurals.grants_health_read_detail_default,
                                    missingRead.size,
                                    missingRead.size,
                                )
                        },
                    actionLabel =
                        when {
                            allGranted -> null
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                res.getString(R.string.grants_health_read_action_settings)
                            else -> res.getString(R.string.grants_health_read_action_request)
                        },
                    action =
                        when {
                            allGranted -> GrantPermissionActionKind.None
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                                )
                            else -> GrantPermissionActionKind.RequestHealthConnectPermissions(missingRead)
                        },
                    fallbackGuidance =
                        if (allGranted) {
                            null
                        } else {
                            res.getString(R.string.grants_health_read_fallback)
                        },
                ),
            )
        }

        if (wantWrite && selectedWrite.isNotEmpty()) {
            val requiredWrite = HealthConnectPermissionCatalog.requiredWritePermissions(selectedWrite)
            val missingWrite = requiredWrite - snapshot.healthConnectGrantedPermissions
            val grantedCount = requiredWrite.size - missingWrite.size
            val allGranted = missingWrite.isEmpty() && requiredWrite.isNotEmpty()
            val previouslyAsked = missingWrite.isNotEmpty() && missingWrite.all { it in snapshot.requestedPermissions }
            val state =
                when {
                    allGranted -> RuntimePermissionState.GRANTED
                    previouslyAsked -> RuntimePermissionState.PERMANENTLY_DENIED
                    else -> RuntimePermissionState.NOT_REQUESTED
                }
            add(
                GrantPermissionItem(
                    id = "health.write",
                    title =
                        res.getQuantityString(
                            R.plurals.grants_health_write_title,
                            selectedWrite.size,
                            selectedWrite.size,
                        ),
                    state = state,
                    statusLabel =
                        when {
                            allGranted && selectedWrite.size < write.size ->
                                res.getString(R.string.grants_health_write_status_available_granted)
                            allGranted ->
                                res.getString(R.string.grants_health_write_status_all_granted)
                            else ->
                                res.getString(
                                    R.string.grants_health_write_status_progress,
                                    grantedCount,
                                    requiredWrite.size,
                                )
                        },
                    detail =
                        when {
                            allGranted -> res.getString(R.string.grants_health_write_detail_all_granted)
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                res.getQuantityString(
                                    R.plurals.grants_health_write_detail_perm_denied,
                                    missingWrite.size,
                                    missingWrite.size,
                                )
                            else ->
                                res.getQuantityString(
                                    R.plurals.grants_health_write_detail_default,
                                    missingWrite.size,
                                    missingWrite.size,
                                )
                        },
                    actionLabel =
                        when {
                            allGranted -> null
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                res.getString(R.string.grants_health_write_action_settings)
                            else -> res.getString(R.string.grants_health_write_action_request)
                        },
                    action =
                        when {
                            allGranted -> GrantPermissionActionKind.None
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                                )
                            else -> GrantPermissionActionKind.RequestHealthConnectPermissions(missingWrite)
                        },
                    fallbackGuidance =
                        if (allGranted) {
                            null
                        } else {
                            res.getString(R.string.grants_health_write_fallback)
                        },
                ),
            )
        }

        if (allowBackground && wantRead && support.allows(HealthConnectPermissionCatalog.backgroundReadPermission)) {
            val bgPerm = HealthConnectPermissionCatalog.backgroundReadPermission
            val bgGranted = bgPerm in snapshot.healthConnectGrantedPermissions
            val bgAsked = !bgGranted && bgPerm in snapshot.requestedPermissions
            val bgState =
                when {
                    bgGranted -> RuntimePermissionState.GRANTED
                    bgAsked -> RuntimePermissionState.PERMANENTLY_DENIED
                    else -> RuntimePermissionState.NOT_REQUESTED
                }
            add(
                GrantPermissionItem(
                    id = "health.background",
                    title = res.getString(R.string.grants_health_bg_title),
                    state = bgState,
                    statusLabel =
                        when {
                            bgGranted -> res.getString(R.string.grants_health_bg_status_allowed)
                            bgAsked -> res.getString(R.string.grants_health_bg_status_settings)
                            else -> res.getString(R.string.grants_health_bg_status_denied)
                        },
                    detail =
                        if (bgGranted) {
                            res.getString(R.string.grants_health_bg_detail_allowed)
                        } else {
                            res.getString(R.string.grants_health_bg_detail_denied)
                        },
                    actionLabel =
                        when {
                            bgGranted -> null
                            bgAsked -> res.getString(R.string.grants_health_bg_action_settings)
                            else -> res.getString(R.string.grants_health_bg_action_request)
                        },
                    action =
                        when {
                            bgGranted -> GrantPermissionActionKind.None
                            bgAsked ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                                )
                            else -> GrantPermissionActionKind.RequestHealthConnectPermissions(setOf(bgPerm))
                        },
                    fallbackGuidance =
                        if (bgGranted) {
                            null
                        } else {
                            res.getString(R.string.grants_health_bg_fallback)
                        },
                ),
            )
        }

        if (wantRead && support.allows(HealthConnectPermissionCatalog.historyReadPermission)) {
            val histPerm = HealthConnectPermissionCatalog.historyReadPermission
            val histGranted = histPerm in snapshot.healthConnectGrantedPermissions
            val histAsked = !histGranted && histPerm in snapshot.requestedPermissions
            val histState =
                when {
                    histGranted -> RuntimePermissionState.GRANTED
                    histAsked -> RuntimePermissionState.PERMANENTLY_DENIED
                    else -> RuntimePermissionState.NOT_REQUESTED
                }
            add(
                GrantPermissionItem(
                    id = "health.history",
                    title = res.getString(R.string.grants_health_history_title),
                    state = histState,
                    statusLabel =
                        res.getString(
                            if (histGranted) {
                                R.string.grants_health_history_status_granted
                            } else {
                                R.string.grants_health_history_status_disabled
                            },
                        ),
                    detail =
                        res.getString(
                            if (histGranted) {
                                R.string.grants_health_history_detail_granted
                            } else {
                                R.string.grants_health_history_detail_disabled
                            },
                        ),
                    actionLabel =
                        when {
                            histGranted -> null
                            histAsked -> res.getString(R.string.grants_health_history_action_settings)
                            else -> res.getString(R.string.grants_health_history_action_request)
                        },
                    action =
                        when {
                            histGranted -> GrantPermissionActionKind.None
                            histAsked ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                                )
                            else -> GrantPermissionActionKind.RequestHealthConnectPermissions(setOf(histPerm))
                        },
                    requiredForSelectedConfig = false,
                ),
            )
        }

        addAll(healthSupportItems(requested, optional, support, locale, res))
        add(healthSourceItem(if (wantRead) read else emptySet(), snapshot, locale, res))
    }
}

private fun evaluateFilesPermissions(
    selectedOperations: Set<MobileOperationType>,
    dataScope: MobileDataScope,
    snapshot: MobileGrantOsPermissionSnapshot,
    availableFolderRootsCount: Int,
    selectedFolderWritable: Boolean,
    nonWritableFolderLabels: List<String> = emptyList(),
    locale: HermesLocale,
    res: Resources,
    allFilesAccessAllowed: Boolean = true,
): List<GrantPermissionItem> {
    val wantsWrite =
        MobileOperationType.CREATE in selectedOperations ||
            MobileOperationType.UPDATE in selectedOperations
    val folderReadinessItems =
        when {
            availableFolderRootsCount == 0 && dataScope.fileRoots.isEmpty() ->
                listOf(
                    GrantPermissionItem(
                        id = "files.folders",
                        title = res.getString(R.string.grants_files_folders_title),
                        state = RuntimePermissionState.NOT_REQUESTED,
                        statusLabel = res.getString(R.string.grants_files_folders_status_none),
                        detail = res.getString(R.string.grants_files_folders_detail),
                        actionLabel = res.getString(R.string.grants_files_folders_action),
                        action = GrantPermissionActionKind.PickSharedFolder,
                        fallbackGuidance = res.getString(R.string.grants_files_folders_fallback),
                    ),
                )
            wantsWrite &&
                !selectedFolderWritable &&
                (
                    dataScope.fileRoots.isNotEmpty() ||
                        (dataScope.fileAccessTier == FileAccessTier.ALL_FILES && availableFolderRootsCount > 0)
                ) -> {
                val detailText =
                    if (nonWritableFolderLabels.isNotEmpty()) {
                        val sep = res.getString(R.string.grants_list_pair, "", "")
                        val names =
                            nonWritableFolderLabels.joinToString(sep) { folder ->
                                res.getString(R.string.grants_files_folder_quote, locale.isolateTitle(folder))
                            }
                        res.getString(R.string.grants_files_folders_write_detail_named, names)
                    } else {
                        res.getString(R.string.grants_files_folders_write_detail_generic)
                    }
                listOf(
                    GrantPermissionItem(
                        id = "files.folders.write",
                        title = res.getString(R.string.grants_files_folders_write_title),
                        state = RuntimePermissionState.DENIED_RETRYABLE,
                        statusLabel = res.getString(R.string.grants_files_folders_write_status_readonly),
                        detail = detailText,
                        actionLabel = res.getString(R.string.grants_files_folders_write_action),
                        action = GrantPermissionActionKind.PickSharedFolder,
                        fallbackGuidance = res.getString(R.string.grants_files_folders_write_fallback),
                    ),
                )
            }
            else -> emptyList()
        }
    return when (dataScope.fileAccessTier) {
        FileAccessTier.ALL_FILES -> {
            val showOpenAllFilesAction = !snapshot.allFilesAccessGranted && allFilesAccessAllowed
            listOf(
                GrantPermissionItem(
                    id = "files.all_files",
                    title = res.getString(R.string.grants_files_all_title),
                    state =
                        if (snapshot.allFilesAccessGranted) {
                            RuntimePermissionState.GRANTED
                        } else {
                            RuntimePermissionState.DENIED_RETRYABLE
                        },
                    statusLabel =
                        res.getString(
                            if (snapshot.allFilesAccessGranted) {
                                R.string.grants_files_all_status_granted
                            } else {
                                R.string.grants_files_all_status_disabled
                            },
                        ),
                    detail =
                        res.getString(
                            if (snapshot.allFilesAccessGranted) {
                                R.string.grants_files_all_detail_granted
                            } else {
                                R.string.grants_files_all_detail_disabled
                            },
                        ),
                    actionLabel =
                        if (showOpenAllFilesAction) {
                            res.getString(R.string.grants_files_all_action)
                        } else {
                            null
                        },
                    action =
                        if (showOpenAllFilesAction) {
                            GrantPermissionActionKind.OpenSystemSettings(
                                SystemPermissionRequest(SystemPermissionDestination.ALL_FILES_ACCESS),
                            )
                        } else {
                            GrantPermissionActionKind.None
                        },
                    fallbackGuidance =
                        if (snapshot.allFilesAccessGranted) {
                            null
                        } else {
                            res.getString(R.string.grants_files_all_fallback)
                        },
                ),
            ) + folderReadinessItems
        }
        FileAccessTier.SPECIFIC_FOLDERS -> folderReadinessItems
        FileAccessTier.DENIED -> emptyList()
    }
}

internal fun summarizeCapabilityOsReadiness(
    capability: MobileCapability,
    grant: MobileCapabilityGrant?,
    snapshot: MobileGrantOsPermissionSnapshot,
    availableFolderRootsCount: Int = 0,
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
): String? {
    if (grant == null || grant.duration == MobileGrantDuration.DENY) return null
    val items =
        evaluateCapabilityPermissionItems(
            capability = capability,
            selectedOperations = grant.allowedOperations,
            dataScope = grant.dataScope,
            allowBackground = grant.allowBackground,
            snapshot = snapshot,
            availableFolderRootsCount = availableFolderRootsCount,
            locale = locale,
            context = context,
        ).filter { it.requiredForSelectedConfig }
    if (capability == MobileCapability.HEALTH) {
        items.firstOrNull { it.action == GrantPermissionActionKind.RefreshHealth }?.let { return it.statusLabel }
    }
    val unavailable = items.firstOrNull { it.state == RuntimePermissionState.UNAVAILABLE }
    if (unavailable != null) return unavailable.statusLabel
    val missing = items.filter { it.state != RuntimePermissionState.GRANTED }
    if (missing.isEmpty()) return null
    val res = context.forHermesLocale(locale).resources
    return when {
        missing.size == 1 ->
            res.getString(R.string.grants_readiness_missing_one, locale.isolateTitle(missing.first().title))
        else ->
            res.getQuantityString(R.plurals.grants_readiness_missing_multiple, missing.size, missing.size)
    }
}

private fun runtimeStatusLabel(
    state: RuntimePermissionState,
    locale: HermesLocale = HermesLocale.ZH_CN,
    res: Resources,
): String = MobileGrantPolicyLabels(locale, res).runtimeStatus(state)

internal tailrec fun Context.findGrantHostActivityOrNull(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findGrantHostActivityOrNull()
        else -> null
    }

private fun readPromptHistory(context: Context): Set<String> =
    runCatching {
        context.applicationContext
            .getSharedPreferences(GRANT_PERMISSION_PROMPT_HISTORY_PREFS, Context.MODE_PRIVATE)
            .all
            .filterValues { it == true }
            .keys
            .toSet()
    }.getOrDefault(emptySet())

private fun recordPromptHistory(
    context: Context,
    addKeys: Collection<String> = emptyList(),
    clearKeys: Collection<String> = emptyList(),
) {
    if (addKeys.isEmpty() && clearKeys.isEmpty()) return
    runCatching {
        val editor =
            context.applicationContext
                .getSharedPreferences(GRANT_PERMISSION_PROMPT_HISTORY_PREFS, Context.MODE_PRIVATE)
                .edit()
        for (key in addKeys) editor.putBoolean(key, true)
        for (key in clearKeys) editor.remove(key)
        editor.apply()
    }
}

/** Only a returned permission result counts as an answer. A dismissed request can be empty. */
internal fun Context.recordMicrophoneResult(results: Map<String, Boolean>) {
    when (results[Manifest.permission.RECORD_AUDIO]) {
        true -> recordPromptHistory(this, clearKeys = listOf(Manifest.permission.RECORD_AUDIO))
        false -> recordPromptHistory(this, addKeys = listOf(Manifest.permission.RECORD_AUDIO))
        null -> Unit
    }
}

internal fun Context.microphonePermission(): RuntimePermissionState {
    val mic = Manifest.permission.RECORD_AUDIO
    val granted = checkSelfPermission(mic) == PackageManager.PERMISSION_GRANTED
    val requested = mic in readPromptHistory(this)
    if (granted && requested) recordPromptHistory(this, clearKeys = listOf(mic))
    return classifyRuntimePermissionState(
        granted = granted,
        shouldShowRationale = !granted && findGrantHostActivityOrNull()?.shouldShowRequestPermissionRationale(mic) == true,
        previouslyRequested = requested,
    )
}

internal fun readAndroidGrantOsPermissionSnapshot(
    context: Context,
    activity: Activity?,
    health: HealthConnectUiProbeState = HealthConnectUiProbeState(),
    healthSourceRefresh: Int? = null,
): MobileGrantOsPermissionSnapshot {
    val app = context.applicationContext

    fun hasPerm(permission: String): Boolean = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    val calendarRead = hasPerm(Manifest.permission.READ_CALENDAR)
    val calendarWrite = hasPerm(Manifest.permission.WRITE_CALENDAR)
    val contactsRead = hasPerm(Manifest.permission.READ_CONTACTS)
    val locationCoarse = hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)
    val locationFine = hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)
    val postNotif = hasPerm(Manifest.permission.POST_NOTIFICATIONS)
    val locationEnabled =
        runCatching {
            app.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
        }.getOrDefault(false)
    val reminderChannelEnabled =
        runCatching {
            if (!postNotif) {
                false
            } else {
                val manager = app.getSystemService(NotificationManager::class.java)
                val existingChannel = manager?.getNotificationChannel(MOBILE_REMINDER_CHANNEL)
                if (existingChannel == null) {
                    manager?.areNotificationsEnabled() == true
                } else {
                    notificationAvailable(app, MOBILE_REMINDER_CHANNEL)
                }
            }
        }.getOrDefault(false)
    val exactAlarm =
        runCatching {
            app.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
        }.getOrDefault(false)
    val allFiles =
        runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
    val accessibilityEnabled =
        runCatching { isScreenControlOsPermissionGranted() }.getOrDefault(false)

    val trackedRuntime =
        listOf(
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    val rationales =
        buildSet {
            if (activity != null) {
                for (perm in trackedRuntime) {
                    if (!hasPerm(perm) && runCatching { activity.shouldShowRequestPermissionRationale(perm) }.getOrDefault(false)) {
                        add(perm)
                    }
                }
            }
        }
    val grantedRuntime = trackedRuntime.filter(::hasPerm)
    val clearKeys =
        buildSet {
            addAll(grantedRuntime)
            if (health.permissionsLoaded) addAll(health.grantedPermissions)
        }
    val existingHistory = readPromptHistory(app)
    val toClear = existingHistory.intersect(clearKeys)
    if (toClear.isNotEmpty()) {
        recordPromptHistory(app, clearKeys = toClear)
    }
    val requestedHistory = existingHistory - toClear

    return MobileGrantOsPermissionSnapshot(
        calendarReadGranted = calendarRead,
        calendarWriteGranted = calendarWrite,
        contactsReadGranted = contactsRead,
        locationServiceEnabled = locationEnabled,
        locationCoarseGranted = locationCoarse,
        locationFineGranted = locationFine,
        postNotificationsGranted = postNotif,
        reminderChannelEnabled = reminderChannelEnabled,
        exactAlarmGranted = exactAlarm,
        allFilesAccessGranted = allFiles,
        accessibilityServiceEnabled = accessibilityEnabled,
        healthConnectAvailability = health.availability,
        healthConnectGrantedPermissions = health.grantedPermissions,
        healthConnectPermissionsLoaded = health.permissionsLoaded,
        healthConnectLoadError = health.loadError,
        healthSupport = health.support,
        healthSourceRefresh = healthSourceRefresh,
        rationalePermissions = rationales,
        requestedPermissions = requestedHistory,
    )
}

/** Navigation has no result to display. Keep a failure only beside the action that failed. */
internal sealed interface GrantPermissionNotice {
    data class LaunchFailure(
        val item: GrantPermissionItem,
        val reason: String,
    ) : GrantPermissionNotice

    data class Folder(
        val message: String,
    ) : GrantPermissionNotice

    fun messageFor(
        items: List<GrantPermissionItem>,
        folderPickerVisible: Boolean = false,
    ): String? =
        when (this) {
            is LaunchFailure -> reason.takeIf { item in items }
            is Folder -> message.takeIf { folderPickerVisible || items.any { it.action == GrantPermissionActionKind.PickSharedFolder } }
        }
}

internal fun GrantPermissionItem.launchNotice(result: SystemPermissionLaunchResult): GrantPermissionNotice? =
    when (result) {
        is SystemPermissionLaunchResult.Launched -> null
        is SystemPermissionLaunchResult.Failed -> GrantPermissionNotice.LaunchFailure(this, result.reason)
    }

internal class MobileGrantPermissionController(
    val snapshot: MobileGrantOsPermissionSnapshot,
    val lastNotice: GrantPermissionNotice?,
    val dispatch: (GrantPermissionItem) -> Unit,
    val refresh: () -> Unit,
)

/**
 * Read-only on-mount and `ON_RESUME` OS permission observer with single-item, user-initiated
 * on-demand permission launchers. Never batch-prompts on startup and never auto-replays any action
 * when permissions are granted or restored.
 */
@Composable
internal fun rememberMobileGrantPermissionController(
    probeHealthConnect: Boolean,
    editor: Pair<MobileCapability, MobileCapabilityGrant?>?,
    snapshotOverride: MobileGrantOsPermissionSnapshot? = null,
    onActionOverride: ((GrantPermissionItem) -> Unit)? = null,
    folderOwner: String? = null,
    folderProfile: String? = null,
    folderSiteKey: String? = null,
    persistOnPick: Boolean = true,
    onFolderPicked: ((String) -> Unit)? = null,
): MobileGrantPermissionController {
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val configuration = LocalConfiguration.current
    val localizedRes = remember(context, locale, configuration) { context.forHermesLocale(locale).resources }
    val activity = LocalActivity.current ?: context.findGrantHostActivityOrNull()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var refreshTick by remember { mutableIntStateOf(0) }
    var lastNotice by remember(folderOwner, folderProfile, folderSiteKey, editor) { mutableStateOf<GrantPermissionNotice?>(null) }
    var health by remember(context, probeHealthConnect, refreshTick, snapshotOverride) { mutableStateOf(HealthConnectUiProbeState()) }
    var pendingRuntimeRequested by remember { mutableStateOf<List<String>>(emptyList()) }
    var pendingHealthRequested by remember { mutableStateOf<Set<String>>(emptySet()) }

    val settingsLauncher = remember(context) { AndroidSystemPermissionLauncher(context) }

    val runtimeLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val asked = pendingRuntimeRequested.ifEmpty { results.keys.toList() }
            pendingRuntimeRequested = emptyList()
            val denied = asked.filter { perm -> results[perm] == false }
            val granted = asked.filter { perm -> results[perm] == true }
            recordPromptHistory(context, addKeys = denied, clearKeys = granted)
            refreshTick++
        }

    val folderPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            if (!isSafeSharedFolderTreeUri(context, uri)) {
                lastNotice = GrantPermissionNotice.Folder(localizedRes.getString(R.string.grants_folder_private_rejected))
                return@rememberLauncherForActivityResult
            }
            val account = DashboardSessions.get(context).account
            val owner = folderOwner ?: account?.storage?.identity
            val profile = folderProfile ?: account?.api?.nativeGateway?.currentProfile
            val siteKey =
                folderSiteKey ?: account
                    ?.api
                    ?.origin
                    ?.toString()
                    ?.removeSuffix("/")
            val label = formatSafFolderLabel(uri.toString(), localizedRes)
            if (!persistOnPick) {
                val flagsReadWrite =
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                val writable =
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(uri, flagsReadWrite)
                        true
                    }.getOrElse {
                        runCatching {
                            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            false
                        }.getOrNull()
                    }
                if (writable == null) {
                    lastNotice = GrantPermissionNotice.Folder(localizedRes.getString(R.string.grants_folder_persist_failed))
                } else {
                    val modeText =
                        localizedRes.getString(
                            if (writable) R.string.grants_folder_mode_read_write else R.string.grants_folder_mode_read_only,
                        )
                    lastNotice =
                        GrantPermissionNotice.Folder(
                            localizedRes.getString(R.string.grants_folder_staged, label, modeText),
                        )
                    onFolderPicked?.invoke(uri.toString())
                    refreshTick++
                }
            } else if (owner != null && profile != null && siteKey != null) {
                val manager = MultiFolderStorageManager(AndroidStorageGrantBackend(context))
                val folders = PhoneFolders(context)
                val persistedLabel = persistedSafFolderLabel(uri.toString())
                val synced =
                    runCatching {
                        val added =
                            runCatching {
                                manager.grantFolder(
                                    owner = owner,
                                    profile = profile,
                                    treeUri = uri.toString(),
                                    label = persistedLabel,
                                    writable = true,
                                    siteKey = siteKey,
                                    allowBatchWrites = false,
                                )
                            }.getOrElse {
                                manager.grantFolder(
                                    owner = owner,
                                    profile = profile,
                                    treeUri = uri.toString(),
                                    label = persistedLabel,
                                    writable = false,
                                    siteKey = siteKey,
                                    allowBatchWrites = false,
                                )
                            }
                        val existing = folders.folder(owner, profile, siteKey)
                        if (existing == null || existing.uri == uri) {
                            folders.choose(owner, profile, uri, edit = added.writable, site = siteKey) { true }
                        }
                        added
                    }
                synced
                    .onSuccess { granted ->
                        runCatching { account?.api?.nativeGateway?.forgetPhoneAccess(profile) }
                        val modeText =
                            localizedRes.getString(
                                if (granted.writable) R.string.grants_folder_mode_read_write else R.string.grants_folder_mode_read_only,
                            )
                        val displayLabel =
                            formatPersistedFolderDisplayLabel(
                                granted.treeUri,
                                granted.label,
                                context,
                                localizedRes,
                            )
                        lastNotice =
                            GrantPermissionNotice.Folder(
                                localizedRes.getString(R.string.grants_folder_granted, displayLabel, modeText),
                            )
                        onFolderPicked?.invoke(granted.treeUri)
                        refreshTick++
                    }.onFailure {
                        lastNotice = GrantPermissionNotice.Folder(localizedRes.getString(R.string.grants_folder_persist_failed))
                    }
            } else {
                lastNotice = GrantPermissionNotice.Folder(localizedRes.getString(R.string.grants_folder_selected, label))
                onFolderPicked?.invoke(uri.toString())
                refreshTick++
            }
        }

    val healthConnectLauncher =
        rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { grantedSet ->
            val asked = pendingHealthRequested
            pendingHealthRequested = emptySet()
            val missing = asked - grantedSet
            recordPromptHistory(context, addKeys = missing, clearKeys = grantedSet)
            refreshTick++
        }

    DisposableEffect(lifecycle, snapshotOverride) {
        if (snapshotOverride != null) return@DisposableEffect onDispose {}
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    refreshTick++
                }
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(context, probeHealthConnect, refreshTick, snapshotOverride) {
        if (snapshotOverride != null || !probeHealthConnect) return@LaunchedEffect
        health = probeHealthConnectState(context)
    }

    val liveSnapshot =
        snapshotOverride
            ?: remember(context, activity, refreshTick, health) {
                readAndroidGrantOsPermissionSnapshot(
                    context = context,
                    activity = activity,
                    health = health,
                    healthSourceRefresh = refreshTick.takeIf { probeHealthConnect },
                )
            }

    fun launchLocationSettings(item: GrantPermissionItem) {
        val candidates =
            listOf(
                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        for (intent in candidates) {
            try {
                context.applicationContext.startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        lastNotice =
            GrantPermissionNotice.LaunchFailure(
                item,
                localizedRes.getString(R.string.grants_location_settings_unavailable),
            )
    }

    val dispatch: (GrantPermissionItem) -> Unit = { item ->
        if (onActionOverride != null) {
            onActionOverride(item)
        } else {
            lastNotice = null
            when (val action = item.action) {
                GrantPermissionActionKind.None -> Unit
                GrantPermissionActionKind.RefreshHealth -> refreshTick++
                is GrantPermissionActionKind.RequestRuntimePermissions -> {
                    if (action.permissions.isNotEmpty()) {
                        if (Manifest.permission.POST_NOTIFICATIONS in action.permissions) {
                            runCatching { MobileReminders(context).prepareChannel() }
                        }
                        pendingRuntimeRequested = action.permissions
                        try {
                            runtimeLauncher.launch(action.permissions.toTypedArray())
                        } catch (_: RuntimeException) {
                            pendingRuntimeRequested = emptyList()
                            val fallback =
                                settingsLauncher.launch(
                                    SystemPermissionRouter.planIntents(
                                        context.packageName,
                                        SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                                    ),
                                )
                            lastNotice = item.launchNotice(fallback)
                        }
                    }
                }
                is GrantPermissionActionKind.RequestHealthConnectPermissions -> {
                    if (action.permissions.isNotEmpty()) {
                        pendingHealthRequested = action.permissions
                        try {
                            healthConnectLauncher.launch(action.permissions)
                        } catch (_: RuntimeException) {
                            pendingHealthRequested = emptySet()
                            val fallback =
                                settingsLauncher.launch(
                                    SystemPermissionRouter.planIntents(
                                        context.packageName,
                                        SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                                    ),
                                )
                            lastNotice = item.launchNotice(fallback)
                        }
                    }
                }
                is GrantPermissionActionKind.OpenSystemSettings -> {
                    if (action.request.destination == SystemPermissionDestination.NOTIFICATION_CHANNEL ||
                        action.request.destination == SystemPermissionDestination.APP_NOTIFICATIONS
                    ) {
                        runCatching { MobileReminders(context).prepareChannel() }
                    }
                    val plan = SystemPermissionRouter.planIntents(context.packageName, action.request)
                    lastNotice = item.launchNotice(settingsLauncher.launch(plan))
                }
                GrantPermissionActionKind.OpenLocationSettings -> launchLocationSettings(item)
                GrantPermissionActionKind.PickSharedFolder -> {
                    try {
                        folderPickerLauncher.launch(null)
                    } catch (_: RuntimeException) {
                        lastNotice = GrantPermissionNotice.Folder(localizedRes.getString(R.string.grants_folder_picker_unavailable))
                    }
                }
            }
        }
    }

    return MobileGrantPermissionController(
        snapshot = liveSnapshot,
        lastNotice = lastNotice,
        dispatch = dispatch,
        refresh = { refreshTick++ },
    )
}

@Composable
internal fun CapabilitySystemPermissionsSection(
    items: List<GrantPermissionItem>,
    onAction: (GrantPermissionItem) -> Unit,
    notice: String? = null,
) {
    if (items.isEmpty() && notice.isNullOrBlank()) return
    val scheme = MaterialTheme.colorScheme
    val cardShape = RoundedCornerShape(14.dp)
    val activeLocale = LocalHermesLocale.current
    val localizedRes = LocalContext.current.forHermesLocale(activeLocale).resources
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (items.isNotEmpty()) {
            Text(
                localizedRes.getString(R.string.grants_system_permissions_heading),
                style = MaterialTheme.typography.labelLarge,
            )
        }
        notice?.takeIf { it.isNotBlank() }?.let { msg ->
            Text(
                msg,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.primary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        for (item in items) {
            val containerColor =
                when (item.state) {
                    RuntimePermissionState.GRANTED -> scheme.surfaceContainer
                    RuntimePermissionState.UNAVAILABLE,
                    RuntimePermissionState.PERMANENTLY_DENIED,
                    -> scheme.errorContainer
                    RuntimePermissionState.NOT_REQUESTED,
                    RuntimePermissionState.DENIED_RETRYABLE,
                    -> scheme.secondaryContainer
                }
            val contentColor =
                when (item.state) {
                    RuntimePermissionState.GRANTED -> scheme.onSurfaceVariant
                    RuntimePermissionState.UNAVAILABLE,
                    RuntimePermissionState.PERMANENTLY_DENIED,
                    -> scheme.onErrorContainer
                    RuntimePermissionState.NOT_REQUESTED,
                    RuntimePermissionState.DENIED_RETRYABLE,
                    -> scheme.onSecondaryContainer
                }
            Surface(
                color = containerColor,
                shape = cardShape,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            item.title,
                            style = MaterialTheme.typography.labelLarge,
                            color = contentColor,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            item.statusLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = contentColor,
                        )
                    }
                    Text(
                        item.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor,
                    )
                    if (item.state == RuntimePermissionState.UNAVAILABLE) {
                        item.fallbackGuidance?.takeIf { it.isNotBlank() }?.let { fallback ->
                            Text(
                                fallback,
                                style = MaterialTheme.typography.bodySmall,
                                color = contentColor,
                            )
                        }
                    }
                    val label = item.actionLabel
                    if (label != null && item.action != GrantPermissionActionKind.None) {
                        HermesButton(
                            text = label,
                            onClick = { onAction(item) },
                            style = HermesButtonStyle.Tonal,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .semantics {
                                        contentDescription = localizedRes.getString(R.string.grants_action_cd, item.title, label)
                                    },
                        )
                    }
                }
            }
        }
    }
}
