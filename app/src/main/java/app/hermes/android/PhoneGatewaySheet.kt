package app.hermes.android

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.SecureFlagPolicy
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerCard
import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.PhoneProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

private suspend fun openPhoneBinding(
    dashboard: DashboardSessions,
    binding: PhoneBinding,
    source: DashboardAccount?,
    requiredReminderLogin: PhoneReminderLogin? = null,
    onPhase: (PhoneStartupPhase) -> Unit,
    finishEditing: suspend (PhoneBinding) -> Unit,
) {
    onPhase(PhoneStartupPhase.START)
    val access = binding.start { onPhase(phoneStartupPhase(it)) }
    currentCoroutineContext().ensureActive()
    if (requiredReminderLogin != null && dashboard.coldReminderRecoveryLogin() !== requiredReminderLogin) {
        throw GatewayIssue("changed")
    }
    onPhase(PhoneStartupPhase.VERIFY)
    dashboard.enterPhone(access, source, requiredReminderLogin) { finishEditing(binding) }
}

/**
 * Shared auto-resume sequence for an already-configured local GatewayService login.
 * Never calls `cancelPhoneResume()`, `forgetPhoneLogin()`, or `setupMode()`.
 */
internal suspend fun recoverSavedPhoneLogin(
    dashboard: DashboardSessions,
    binding: PhoneBinding,
    expectedHome: String? = dashboard.resumeHome,
    source: DashboardAccount? = null,
    requiredReminderLogin: PhoneReminderLogin? = null,
    onSettings: (ProviderSummary) -> Unit = {},
    onPhase: (PhoneStartupPhase) -> Unit = {},
    canOpen: (ProviderSummary) -> Boolean = { true },
    onMismatch: () -> Unit = {},
    finishEditing: suspend (PhoneBinding) -> Unit = {},
): Boolean {
    if (requiredReminderLogin != null && dashboard.coldReminderRecoveryLogin() !== requiredReminderLogin) {
        onMismatch()
        return false
    }
    onPhase(PhoneStartupPhase.BIND)
    val saved = binding.bind()
    onSettings(saved)
    if (!canOpen(saved) ||
        !saved.configured ||
        expectedHome == null ||
        saved.home != expectedHome ||
        saved.home != dashboard.resumeHome ||
        (
            requiredReminderLogin != null &&
                (
                    dashboard.coldReminderRecoveryLogin() !== requiredReminderLogin ||
                        saved.home != requiredReminderLogin.home
                )
        )
    ) {
        onMismatch()
        return false
    }
    openPhoneBinding(dashboard, binding, source, requiredReminderLogin, onPhase, finishEditing)
    return true
}

internal suspend fun recoverSavedPhoneLogin(
    context: Context,
    dashboard: DashboardSessions,
    expectedLogin: PhoneReminderLogin,
    onPhase: (PhoneStartupPhase) -> Unit = {},
): Boolean {
    val binding = PhoneBinding(context.applicationContext)
    return try {
        recoverSavedPhoneLogin(
            dashboard = dashboard,
            binding = binding,
            expectedHome = expectedLogin.home,
            source = null,
            requiredReminderLogin = expectedLogin,
            onPhase = onPhase,
        )
    } finally {
        if (dashboard.account
                ?.api
                ?.phone
                ?.binding !== binding
        ) {
            binding.close()
        }
    }
}

internal fun DashboardSessions.phoneSettingsEntry(localName: String): List<SettingsServerEntry> {
    val current =
        account
            ?.api
            ?.phone
            ?.binding
            ?.alive == true
    val origin = phoneOrigin.toString()
    val health = if (current) ServerHealthSnapshot(origin, ServerHealthState.HEALTHY) else null
    return listOf(SettingsServerEntry(origin, localName, localName, health, isCurrent = current, signedIn = current, isLocal = true))
}

internal fun DashboardSessions.phoneQuickEntry(localName: String) =
    phoneSettingsEntry(localName).map {
        SidebarServerQuickOption(it.originKey, it.name, health = it.health, isCurrent = it.isCurrent, isLocal = true)
    }

@Composable
internal fun PhoneServerRow(
    entry: SettingsServerEntry,
    index: Int,
    count: Int,
    open: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().hermesSegmentedCard(index, count).padding(horizontal = 4.dp, vertical = 2.dp)) {
        HermesListRow(
            title = if (entry.isCurrent) entry.name else stringResource(R.string.parity_top_run_phone),
            icon = AppIconName.Server,
            trailingContent = {
                if (entry.isCurrent) {
                    Text(stringResource(R.string.parity_top_running), color = MaterialTheme.colorScheme.primary)
                } else {
                    AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            onClick = open,
        )
    }
}

/** Give port help only if removing the empty port makes the complete address valid. */
internal fun phoneEntryAddressProblem(
    address: String,
    fallback: String,
    locale: HermesLocale,
    context: Context,
): String {
    val raw = address.trim()
    val authority = raw.substringAfter("://", "").substringBefore('/')
    if (!authority.endsWith(':')) return fallback
    val host = authority.dropLast(1)
    if (':' in host && !host.endsWith(']')) return fallback
    val corrected = raw.replaceFirst("://$authority", "://$host")
    if (PhoneProtocol.endpoint(corrected) == null) return fallback
    return context.forHermesLocale(locale).resources.getString(R.string.grants_phone_entry_port_help)
}

@StringRes
private fun phoneFailure(reason: String): Int =
    when (reason) {
        "storage" -> R.string.parity_start_setup_space
        "archive" -> R.string.parity_start_setup_archive
        "config" -> R.string.parity_start_setup_config
        "denied" -> R.string.parity_start_setup_denied
        "expired" -> R.string.parity_start_setup_expired
        "login" -> R.string.parity_start_setup_login
        "offline" -> R.string.parity_start_setup_offline
        "network_restricted" -> R.string.parity_start_setup_limit
        "changed" -> R.string.parity_start_setup_changed
        "directory" -> R.string.parity_start_setup_directory
        "launch" -> R.string.parity_start_setup_launch
        "timeout" -> R.string.parity_start_setup_timeout
        "startup", "exited" -> R.string.parity_start_setup_failed
        "bind_cancelled" -> R.string.parity_start_setup_cancelled
        else -> R.string.parity_start_setup_unavailable
    }

@Composable
internal fun ConnectionHeader(
    local: Boolean,
    enabled: Boolean,
    switch: (() -> Unit)?,
) {
    ConnectionHeader(local = local, enabled = enabled, onAbout = null, switch = switch)
}

@Composable
internal fun ConnectionHeader(
    local: Boolean,
    enabled: Boolean,
    onAbout: (() -> Unit)?,
    switch: (() -> Unit)?,
) {
    val dimens = HermesDesign.dimens
    val space = dimens.spacing
    val sizes = dimens.sizes
    val styles = HermesDesign.typography
    val colors = HermesDesign.colors
    val fontScale = LocalDensity.current.fontScale
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(space.messageGap),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val avatarSize = sizes.iconButtonCompact
            val stackAvatar = fontScale >= 1.25f && maxWidth < 320.dp
            val identityText: @Composable (Modifier) -> Unit = { textModifier ->
                Column(textModifier) {
                    Text(
                        "Hermes Android",
                        style = styles.titleLarge,
                        color = colors.onSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        stringResource(R.string.parity_start_client),
                        style = styles.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            val identityBlock: @Composable (Modifier) -> Unit = { blockModifier ->
                if (stackAvatar) {
                    Column(blockModifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(space.xs)) {
                        LauncherArtwork(avatarSize)
                        identityText(Modifier.fillMaxWidth())
                    }
                } else {
                    Row(
                        blockModifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(space.md),
                    ) {
                        LauncherArtwork(avatarSize)
                        identityText(Modifier.weight(1f))
                    }
                }
            }
            if (onAbout == null) {
                identityBlock(Modifier.fillMaxWidth())
            } else {
                val hGap = space.sm
                val vGap = space.xs
                Layout(
                    content = {
                        Box { identityBlock(Modifier) }
                        Box {
                            TextButton(
                                onClick = onAbout,
                                enabled = enabled,
                                modifier = Modifier.heightIn(min = sizes.minTouchTarget).testTag("connection-about"),
                            ) {
                                AboutClientLabel(compact = true)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { measurables, constraints ->
                    val gapPx = hGap.roundToPx()
                    val wrapGapPx = vGap.roundToPx()
                    val loose = constraints.copy(minWidth = 0, minHeight = 0)
                    val aboutPlaceable = measurables[1].measure(loose)
                    val identityNeeded = measurables[0].maxIntrinsicWidth(Constraints.Infinity)
                    if (!stackAvatar && identityNeeded + gapPx + aboutPlaceable.width <= constraints.maxWidth) {
                        val remaining = (constraints.maxWidth - aboutPlaceable.width - gapPx).coerceAtLeast(0)
                        val identityPlaceable = measurables[0].measure(loose.copy(minWidth = remaining, maxWidth = remaining))
                        val height = maxOf(identityPlaceable.height, aboutPlaceable.height)
                        layout(constraints.maxWidth, height) {
                            identityPlaceable.placeRelative(0, (height - identityPlaceable.height) / 2)
                            aboutPlaceable.placeRelative(
                                constraints.maxWidth - aboutPlaceable.width,
                                (height - aboutPlaceable.height) / 2,
                            )
                        }
                    } else {
                        val fullWidth = constraints.copy(minWidth = constraints.maxWidth, maxWidth = constraints.maxWidth, minHeight = 0)
                        val identityPlaceable = measurables[0].measure(fullWidth)
                        val height = identityPlaceable.height + wrapGapPx + aboutPlaceable.height
                        layout(constraints.maxWidth, height) {
                            identityPlaceable.placeRelative(0, 0)
                            aboutPlaceable.placeRelative(0, identityPlaceable.height + wrapGapPx)
                        }
                    }
                }
            }
        }
        if (switch != null) {
            val index = if (local) 0 else 1
            HermesSegmentedControl(
                options =
                    listOf(
                        stringResource(R.string.parity_start_local_tab),
                        stringResource(R.string.parity_start_server_tab),
                    ),
                selectedIndex = index,
                onSelect = { if (it != index) switch() },
                modifier = Modifier.fillMaxWidth().testTag("connection-mode"),
                enabled = enabled,
                large = true,
            )
        }
    }
}

@Composable
internal fun PhoneConnectionRecovery(
    problem: String?,
    lostPhone: Boolean,
    onRetry: (() -> Unit)?,
    onRemote: (() -> Unit)?,
) {
    val error =
        problem?.let { stringResource(phoneFailure(it)) }
            ?: stringResource(R.string.parity_start_phone_stopped).takeIf { lostPhone }
    if (error != null) {
        SettingsNoticeCard(
            text = error,
            modifier = Modifier.testTag("local-error").semantics { liveRegion = LiveRegionMode.Polite },
            tone = if (problem == "bind_cancelled") HermesBadgeTone.Neutral else HermesBadgeTone.Danger,
        )
    }
    if (onRetry != null) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HermesButton(
                text = stringResource(R.string.parity_start_reconnect),
                onClick = onRetry,
                style = HermesButtonStyle.Tonal,
                modifier = Modifier.fillMaxWidth(),
            )
            if (onRemote != null) {
                HermesButton(
                    text = stringResource(R.string.parity_start_sign_in),
                    onClick = onRemote,
                    style = HermesButtonStyle.Text,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

internal data class PhoneRunningDialogLabels(
    val title: String,
    val message: String,
    val manage: String,
    val cancel: String,
    val stop: String,
)

internal fun phoneRunningDialogLabels(
    locale: HermesLocale,
    context: Context,
): PhoneRunningDialogLabels {
    val res = context.forHermesLocale(locale).resources
    return PhoneRunningDialogLabels(
        title = res.getString(R.string.grants_phone_running_title),
        message = res.getString(R.string.grants_phone_running_message),
        manage = res.getString(R.string.grants_phone_running_manage),
        cancel = res.getString(R.string.grants_phone_running_cancel),
        stop = res.getString(R.string.grants_phone_running_stop),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneGatewaySheet(
    dashboard: DashboardSessions,
    draft: PhoneEntryDraft? = null,
    questions: SharedContentInbox? = null,
) {
    SelfAppControlGuard.ProtectScreen()
    val source = remember { dashboard.account }
    if (source?.api?.phone != null) {
        val scheme = MaterialTheme.colorScheme
        val running = phoneRunningDialogLabels(LocalHermesLocale.current, LocalContext.current)
        val stackVertically = LocalDensity.current.fontScale >= 1.5f
        if (stackVertically) {
            Dialog(onDismissRequest = dashboard::dismissPhone) {
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = scheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            running.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.onSurface,
                        )
                        Text(
                            running.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HermesButton(
                                text = running.manage,
                                onClick = { dashboard.leavePhone(true) },
                                style = HermesButtonStyle.Primary,
                                modifier = Modifier.fillMaxWidth().testTag("local-edit"),
                                maxLines = Int.MAX_VALUE,
                                centerWrappedLabel = true,
                            )
                            HermesButton(
                                text = running.stop,
                                onClick = { dashboard.leavePhone(false) },
                                style = HermesButtonStyle.Danger,
                                modifier = Modifier.fillMaxWidth().testTag("local-stop"),
                                maxLines = Int.MAX_VALUE,
                                centerWrappedLabel = true,
                            )
                            HermesButton(
                                text = running.cancel,
                                onClick = dashboard::dismissPhone,
                                style = HermesButtonStyle.Tonal,
                                modifier = Modifier.fillMaxWidth(),
                                maxLines = Int.MAX_VALUE,
                                centerWrappedLabel = true,
                            )
                        }
                    }
                }
            }
            return
        }
        AlertDialog(
            onDismissRequest = dashboard::dismissPhone,
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = {
                Text(
                    running.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Text(
                    running.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = running.manage,
                        onClick = { dashboard.leavePhone(true) },
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.fillMaxWidth().testTag("local-edit"),
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HermesButton(
                            text = running.cancel,
                            onClick = dashboard::dismissPhone,
                            style = HermesButtonStyle.Tonal,
                            modifier = Modifier.weight(1f),
                        )
                        HermesButton(
                            text = running.stop,
                            onClick = { dashboard.leavePhone(false) },
                            style = HermesButtonStyle.Danger,
                            modifier = Modifier.weight(1f).testTag("local-stop"),
                        )
                    }
                }
            },
        )
        return
    }
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val standaloneLauncher = StandaloneRuntimeLaunchers.current()
    var showStandaloneSheet by rememberSaveable { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val binding = remember(attempt) { PhoneBinding(context) }
    DisposableEffect(binding) {
        onDispose {
            if (dashboard.account
                    ?.api
                    ?.phone
                    ?.binding !== binding
            ) {
                dashboard.clearPhoneStartupHandoff()
                binding.close()
            }
        }
    }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var settings by remember(binding) { mutableStateOf<ProviderSummary?>(null) }
    var form by remember { mutableStateOf(PhoneSetupForm()) }
    val services = rememberPublicServices()
    // Deliberately excluded from saved instance state, drafts, logs and account exports.
    var secret by remember { mutableStateOf("") }
    val key = secret.trim()

    fun eraseInput() {
        secret = ""
    }

    fun updateForm(next: PhoneSetupForm) {
        form = next
        draft?.form = next
    }
    var authorizing by remember(binding) { mutableStateOf<AccountProvider?>(null) }
    ProtectSetupSecrets(key.isNotEmpty() || authorizing != null)
    var phase by remember(binding) { mutableStateOf<PhoneStartupPhase?>(PhoneStartupPhase.BIND) }
    var operation by remember(binding) { mutableStateOf<Job?>(null) }
    val busy = phase != null
    var editingPreview by remember(binding) { mutableStateOf(false) }
    var readyForChat by remember(binding) { mutableStateOf(false) }
    var problem by remember(binding) { mutableStateOf<String?>(null) }
    var confirmForget by remember { mutableStateOf(false) }
    val active = form.active
    val label = form.label
    val details = form.details
    val mode = form.mode
    val base = form.base
    val model = form.model
    val endpoint = PhoneProtocol.endpoint(base)
    val selected = settings?.profiles?.firstOrNull { it.id == active }
    val account = selected?.account
    var authTab by remember(binding) { mutableIntStateOf(0) }
    LaunchedEffect(account) {
        authTab = if (account != null) 1 else 0
    }
    val reuse = phoneCanReuseKey(selected, endpoint, key)
    val knownServiceLabel =
        localServiceTemplates
            .firstOrNull { it.baseUrl == endpoint?.toString() }
            ?.displayLabel(context, locale)
    val name =
        label.trim().ifEmpty {
            knownServiceLabel
                ?: endpoint?.let(PhoneProtocol::label)
                ?: customServiceName(locale)
        }
    val missing = phoneAddressProblem(endpoint, key, reuse, locale)
    val addressProblem =
        if (account == null && details && endpoint == null && missing != null) {
            phoneEntryAddressProblem(base, missing, locale, context)
        } else {
            null
        }
    val invalidKey = account == null && key.isNotEmpty() && !PhoneProtocol.validKey(key)
    val savedAccounts =
        remember(settings) {
            buildMap<AccountProvider, SavedService> {
                settings?.profiles.orEmpty().forEach { item ->
                    val provider = item.account ?: return@forEach
                    putIfAbsent(provider, item)
                }
            }
        }

    fun pick(
        item: SavedService?,
        address: String = PhoneProtocol.OLLAMA,
    ) {
        eraseInput()
        problem = null
        val next =
            if (item != null) {
                form.pickSaved(item)
            } else {
                val templateMode = localServiceTemplates.firstOrNull { it.baseUrl == address }?.apiMode
                form.pickTemplate(address, templateMode)
            }
        updateForm(next)
    }

    suspend fun guarded(
        initial: PhoneStartupPhase,
        block: suspend () -> Unit,
    ) {
        if (operation != null) return
        val job = currentCoroutineContext().job
        operation = job
        phase = initial
        problem = null
        try {
            block()
        } catch (_: TimeoutCancellationException) {
            problem = "timeout"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: GatewayIssue) {
            problem = failure.reason
        } catch (_: ApiException) {
            problem = "directory"
        } catch (_: Exception) {
            problem = "closed"
        } finally {
            if (operation === job) {
                operation = null
                phase = null
                if (problem != null && dashboard.resumeHome != null) dashboard.cancelPhoneResume()
            }
        }
    }

    suspend fun finishPreviewEditing(activeBinding: PhoneBinding) {
        readyForChat = true
        activeBinding.onLost = { editingPreview = false }
        try {
            if (activeBinding.alive) snapshotFlow { editingPreview }.first { !it }
        } finally {
            activeBinding.onLost = null
            readyForChat = false
        }
    }

    suspend fun open() {
        openPhoneBinding(
            dashboard = dashboard,
            binding = binding,
            source = source,
            onPhase = { phase = it },
            finishEditing = ::finishPreviewEditing,
        )
    }

    fun cancelStart(openRemote: Boolean = false) {
        if (phase?.canCancel != true || dashboard.account !== source) return
        val bindingOnly = phase == PhoneStartupPhase.BIND
        operation?.cancel()
        operation = null
        phase = null
        dashboard.clearPhoneStartupHandoff()
        if (source != null) {
            dashboard.dismissPhone()
            return
        }
        if (openRemote) {
            binding.close()
            settings = null
            dashboard.dismissPhone()
            return
        }
        dashboard.cancelPhoneResume()
        if (bindingOnly) {
            binding.close()
            settings = null
            problem = "bind_cancelled"
        } else {
            phase = PhoneStartupPhase.CANCEL
            scope.launch {
                try {
                    binding.cancelStartup()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Last unbind also closes the worker, including an interrupted directory check.
                } finally {
                    binding.close()
                }
                attempt++
            }
        }
    }

    LaunchedEffect(binding) {
        if (!binding.alive && phase == null) return@LaunchedEffect
        guarded(PhoneStartupPhase.BIND) {
            recoverSavedPhoneLogin(
                dashboard = dashboard,
                binding = binding,
                expectedHome = dashboard.resumeHome,
                source = source,
                onSettings = { saved ->
                    settings = saved
                    val restored = draft?.form
                    if (restored != null && (restored.active.isEmpty() || saved.profiles.any { it.id == restored.active })) {
                        updateForm(restored)
                    } else {
                        pick(saved.profiles.firstOrNull())
                    }
                },
                onPhase = { phase = it },
                canOpen = { attempt == 0 && !showStandaloneSheet },
                onMismatch = { dashboard.clearPhoneStartupHandoff() },
                finishEditing = ::finishPreviewEditing,
            )
        }
    }

    if (confirmForget) {
        SettingsConfirmDialog(
            title = stringResource(R.string.parity_start_remove_local, LocalHermesLocale.current.isolateTitle(name)),
            impact =
                if (account == null) {
                    stringResource(R.string.parity_start_remove_key)
                } else {
                    stringResource(R.string.parity_start_remove_login, LocalHermesLocale.current.isolateTitle(name))
                },
            cancelLabel = stringResource(R.string.parity_action_cancel),
            confirmLabel = stringResource(R.string.parity_start_remove),
            destructive = true,
            onConfirm = {
                confirmForget = false
                scope.launch {
                    guarded(PhoneStartupPhase.FORGET) {
                        binding.forget(active)
                        settings = binding.settings()
                        pick(settings?.profiles?.firstOrNull())
                    }
                }
            },
            onDismiss = { confirmForget = false },
        )
    }

    val catalog =
        remember(active, endpoint, mode, account) {
            account?.serviceTarget(ServiceAction.DISCOVER) ?: catalogTarget(active, endpoint, mode)
        }
    val catalogState = rememberServiceState(services, catalog)
    val startDisabled =
        if (authTab == 1 && account == null) {
            stringResource(R.string.parity_start_auth_required)
        } else {
            phoneStartRequirement(missing, model, catalogState.issue, locale)
        }
    val showForm = authorizing == null && !busy && settings != null && problem !in listOf("closed", "changed")

    // A correction invalidates a refusal for the previous secret only. Respect rate limits.
    var ready by remember(catalog) { mutableStateOf(false) }
    LaunchedEffect(catalog, key) {
        if (ready && services.state(catalog).issue in setOf(ServiceIssue.AUTHENTICATION, ServiceIssue.PERMISSION)) {
            services.forget(catalog)
        }
        ready = true
    }

    val standalone = source == null
    val resuming = standalone && busy && dashboard.resumeHome != null
    val previewHome =
        if (source == null && busy) {
            val expected = dashboard.resumeHome?.takeIf(PhoneProtocol.instance::matches)
            val bound = settings?.home
            if (expected != null && (bound == null || bound == expected)) expected else null
        } else {
            null
        }
    val freshBindingShimmer = busy && !resuming && phase == PhoneStartupPhase.BIND && settings == null
    val fullScreenPreview = resuming && previewHome != null
    PhoneEntrySurface(
        standalone = standalone,
        showAbout = !busy && authorizing == null,
        handleBack = !standalone || authorizing != null || phase != null,
        scrollContent = !fullScreenPreview,
        leave = {
            when {
                authorizing != null -> authorizing = null
                phase != null -> cancelStart()
                else -> dashboard.dismissPhone()
            }
        },
        footer =
            when {
                showForm -> {
                    {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (startDisabled != null) {
                                Text(
                                    text = startDisabled,
                                    modifier = Modifier.fillMaxWidth().testTag("local-start-hint"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color =
                                        if (invalidKey || (model.isNotBlank() && !PhoneProtocol.modelId.matches(model.trim()))) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    maxLines = 2,
                                )
                            }
                            Button(
                                onClick = {
                                    focus.clearFocus()
                                    scope.launch {
                                        guarded(PhoneStartupPhase.CONFIGURE) {
                                            val current = settings
                                            val targetId = phoneConfigureProfileId(active, selected, endpoint, key)
                                            if (selected == null ||
                                                targetId != selected.id ||
                                                selected != current?.profiles?.firstOrNull() ||
                                                key.isNotEmpty() ||
                                                endpoint.toString() != selected.address ||
                                                model.trim() != selected.model ||
                                                name != selected.label ||
                                                mode != selected.apiMode
                                            ) {
                                                binding.configure(targetId, name, base, model, key, reuse, mode)
                                                eraseInput()
                                                settings = binding.settings()
                                                pick(settings?.profiles?.firstOrNull())
                                            }
                                            open()
                                        }
                                    }
                                },
                                enabled = startDisabled == null,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("local-start"),
                            ) {
                                Text(
                                    stringResource(
                                        if (problem == null) R.string.parity_start_launch else R.string.parity_start_relaunch,
                                    ),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (standaloneLauncher != null && authTab == 0) {
                                HermesButton(
                                    text =
                                        stringResource(
                                            if (startDisabled == null) {
                                                R.string.standalone_runtime_save_and_open
                                            } else {
                                                R.string.standalone_runtime_entry_title
                                            },
                                        ),
                                    style = HermesButtonStyle.Tonal,
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth().testTag("local-save-open-standalone"),
                                    leadingIcon = AppIconName.Shield,
                                    onClick = {
                                        focus.clearFocus()
                                        if (startDisabled == null) {
                                            scope.launch {
                                                var savedOk = false
                                                guarded(PhoneStartupPhase.CONFIGURE) {
                                                    val current = settings
                                                    val targetId = phoneConfigureProfileId(active, selected, endpoint, key)
                                                    if (selected == null ||
                                                        targetId != selected.id ||
                                                        selected != current?.profiles?.firstOrNull() ||
                                                        key.isNotEmpty() ||
                                                        endpoint.toString() != selected.address ||
                                                        model.trim() != selected.model ||
                                                        name != selected.label ||
                                                        mode != selected.apiMode
                                                    ) {
                                                        binding.configure(targetId, name, base, model, key, reuse, mode)
                                                        eraseInput()
                                                        settings = binding.settings()
                                                        pick(settings?.profiles?.firstOrNull())
                                                    }
                                                    savedOk = true
                                                }
                                                if (savedOk) {
                                                    showStandaloneSheet = true
                                                }
                                            }
                                        } else {
                                            showStandaloneSheet = true
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                freshBindingShimmer -> {
                    {
                        HermesShimmerBox(
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                            shape = RoundedCornerShape(16.dp),
                        )
                    }
                }
                else -> null
            },
    ) { openAbout ->
        val scheme = MaterialTheme.colorScheme
        val cardShape = RoundedCornerShape(16.dp)
        Column(
            (if (fullScreenPreview) Modifier.fillMaxSize() else Modifier.fillMaxWidth())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (!standalone) {
                Text(stringResource(R.string.parity_start_local_run), style = MaterialTheme.typography.headlineSmall)
            } else if (!resuming) {
                ConnectionHeader(
                    local = true,
                    enabled = !busy && authorizing == null,
                    onAbout =
                        openAbout?.let { open ->
                            {
                                focus.clearFocus()
                                open()
                            }
                        },
                ) {
                    focus.clearFocus()
                    dashboard.dismissPhone()
                }
            }
            if (standalone) MobileReminderCancellationReview(includeExit = true)
            val provider = authorizing
            if (provider != null) {
                PhoneAccountLogin(
                    provider = provider,
                    signIn = { service, onCode ->
                        val target = service.serviceTarget(ServiceAction.CONNECT)

                        fun accessFailure(issue: ServiceIssue) =
                            GatewayIssue(if (issue == ServiceIssue.APP_RESTRICTED) "network_restricted" else "offline")
                        services.network.accessIssue?.let { throw accessFailure(it) }
                        val observation = services.begin(target)
                        try {
                            binding.signIn(service, onCode).also { observation.success() }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: GatewayIssue) {
                            val issue = services.network.accessIssue
                            when {
                                issue != null -> {
                                    observation.failure(issue)
                                    throw accessFailure(issue)
                                }
                                failure.reason in listOf("expired", "denied") -> observation.failure(ServiceIssue.AUTHENTICATION)
                                else -> observation.unknown()
                            }
                            throw failure
                        }
                    },
                    approved = { id ->
                        val saved = binding.settings()
                        val profile = saved.profiles.single { it.id == id && it.account == provider }
                        settings = saved
                        pick(profile)
                        authorizing = null
                    },
                    failed = {
                        authorizing = null
                        problem = it
                    },
                    cancel = { authorizing = null },
                )
            } else if (busy) {
                val current = phase ?: return@Column
                val enterChatAction: (() -> Unit)? =
                    if (readyForChat) {
                        {
                            focus.clearFocus()
                            editingPreview = false
                        }
                    } else {
                        null
                    }
                PhoneStartupStatus(
                    phase = current,
                    resuming = resuming,
                    readyForChat = readyForChat,
                    onEnterChat = enterChatAction,
                ) { cancelStart() }
                if (freshBindingShimmer) {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(cardShape)
                                .background(scheme.surfaceContainerLow, cardShape)
                                .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.36f).height(16.dp), shape = RoundedCornerShape(6.dp))
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(40.dp), shape = RoundedCornerShape(12.dp))
                        HermesShimmerCard(lines = 2, showLeadingCircle = true)
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp))
                    }
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(cardShape)
                                .background(scheme.surfaceContainerLow, cardShape)
                                .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.28f).height(16.dp), shape = RoundedCornerShape(6.dp))
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp))
                    }
                } else if (previewHome != null) {
                    Box(modifier = if (fullScreenPreview) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth()) {
                        PhoneStartupPreview(
                            home = previewHome,
                            authorized = { dashboard.phoneStartupBots?.contains(it) != false },
                            // Never stamp a provider-list head onto an arbitrary Bot or session preview.
                            configuredModel = null,
                            canSwitchRemote = current.canCancel,
                            onSwitchRemote = { cancelStart(openRemote = true) },
                            questions = questions,
                            onHandoffChanged = { handoff ->
                                editingPreview = handoff?.editing == true
                                dashboard.updatePhoneStartupHandoff(handoff)
                            },
                            onEnterChat = enterChatAction,
                            fillHeight = fullScreenPreview,
                        ) {
                            phase != null &&
                                dashboard.phoneSheet &&
                                dashboard.account == null &&
                                dashboard.resumeHome == previewHome &&
                                (settings == null || (settings?.home == previewHome && binding.alive))
                        }
                    }
                }
            } else {
                val reconnect = settings == null || problem in listOf("closed", "changed", "bind_cancelled")
                PhoneConnectionRecovery(
                    problem = problem,
                    lostPhone = dashboard.lostPhone,
                    onRetry = if (reconnect) ({ attempt++ }) else null,
                    onRemote = if (standalone) dashboard::dismissPhone else null,
                )
                if (!reconnect) {
                    if (questions != null && questions.unassignedCount > 0) {
                        SettingsNoticeCard(
                            text = stringResource(R.string.parity_start_local_shared, questions.unassignedCount),
                            tone = HermesBadgeTone.Secondary,
                            iconRes = R.drawable.ic_share,
                        )
                    }
                    // Card 1: 模型服务与认证
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(cardShape)
                                .background(scheme.surfaceContainerLow, cardShape)
                                .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.parity_start_local_auth),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.onSurface,
                        )
                        HermesSegmentedControl(
                            options =
                                listOf(
                                    stringResource(R.string.parity_start_api_key),
                                    stringResource(R.string.parity_start_subscription),
                                ),
                            selectedIndex = authTab,
                            onSelect = { nextTab ->
                                focus.clearFocus()
                                problem = null
                                authTab = nextTab
                                if (nextTab == 0 && account != null) {
                                    pick(settings?.profiles?.firstOrNull { it.account == null })
                                } else if (nextTab == 1 && account == null) {
                                    settings?.profiles?.firstOrNull { it.account != null }?.let { pick(it) }
                                }
                            },
                            modifier = Modifier.fillMaxWidth().testTag("local-auth-mode"),
                        )
                        if (authTab == 0) {
                            val fieldShape = RoundedCornerShape(14.dp)
                            ServiceChoice(
                                settings?.profiles.orEmpty().filter { it.account == null },
                                active,
                                name,
                                choose = { pick(it) },
                                create = { pick(null, it) },
                                customize = { updateForm(form.toggleDetails()) },
                            )
                            if (details) {
                                OutlinedTextField(
                                    value = label,
                                    onValueChange = { updateForm(form.editLabel(it)) },
                                    label = { Text(stringResource(R.string.parity_start_provider_name)) },
                                    placeholder = { Text(name) },
                                    singleLine = true,
                                    shape = fieldShape,
                                    modifier = Modifier.fillMaxWidth().testTag("local-name"),
                                )
                                OutlinedTextField(
                                    value = base,
                                    onValueChange = {
                                        val (next, clearSecret) =
                                            form.editAddress(it, selected) { url ->
                                                localServiceTemplates
                                                    .firstOrNull { template -> template.baseUrl == url.toString() }
                                                    ?.apiMode
                                            }
                                        if (clearSecret) eraseInput()
                                        updateForm(next)
                                        problem = null
                                    },
                                    label = { Text(stringResource(R.string.parity_start_service_address)) },
                                    placeholder = { Text("https://example.com/v1") },
                                    singleLine = true,
                                    isError = base.isNotEmpty() && endpoint == null,
                                    supportingText =
                                        if (base.isNotEmpty() && addressProblem != null) {
                                            { Text(addressProblem, Modifier.testTag("local-requirement")) }
                                        } else {
                                            null
                                        },
                                    shape = fieldShape,
                                    modifier = Modifier.fillMaxWidth().testTag("local-url"),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                                )
                                PhoneProtocolChoice(mode) {
                                    updateForm(form.editMode(it))
                                    problem = null
                                }
                            }
                            PhoneLocalApiKeyField(
                                value = secret,
                                onValueChange = {
                                    secret = it
                                    problem = null
                                },
                                reuse = reuse,
                                isError = invalidKey,
                                supportingText =
                                    if (invalidKey) {
                                        {
                                            Text(
                                                stringResource(R.string.parity_start_invalid_key),
                                                Modifier.testTag("local-requirement"),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                shape = fieldShape,
                            )
                            if (endpoint != null) {
                                Text(
                                    text =
                                        phoneReceiverNotice(
                                            endpoint,
                                            account = null,
                                            serviceLabel = name,
                                            sendsKey = key.isNotEmpty() || reuse,
                                            locale = locale,
                                        ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.fillMaxWidth().testTag("local-receiver-notice"),
                                )
                            }
                        } else {
                            PhoneAccountProviderList(
                                selected = account,
                                savedAccounts = savedAccounts,
                                onSelectSaved = { saved ->
                                    focus.clearFocus()
                                    pick(saved)
                                },
                                onAuthorize = { chosen ->
                                    focus.clearFocus()
                                    problem = null
                                    authorizing = chosen
                                },
                            )
                            if (account != null && endpoint != null) {
                                Text(
                                    text =
                                        phoneReceiverNotice(
                                            endpoint,
                                            account = account,
                                            serviceLabel = name,
                                            sendsKey = false,
                                            locale = locale,
                                        ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.fillMaxWidth().testTag("local-receiver-notice"),
                                )
                            }
                        }
                    }

                    // Card 2: 默认模型
                    if (authTab == 0 || account != null) {
                        androidx.compose.runtime.key(binding, active, endpoint, mode, key, reuse, authTab) {
                            val displayed = form
                            val displayedTab = authTab
                            PhoneModelPicker(
                                services = services,
                                target = catalog,
                                model = model,
                                usable = missing == null && (authTab == 0 || account != null),
                                onChange = {
                                    updateForm(form.editModel(it))
                                    problem = null
                                },
                                isCurrent = {
                                    phase == null &&
                                        authorizing == null &&
                                        problem != "closed" &&
                                        problem != "changed" &&
                                        authTab == displayedTab &&
                                        secret.trim() == key &&
                                        form.matchesCatalog(displayed, selected, settings)
                                },
                                discover = {
                                    binding.discover(phoneDiscoverProfileId(selected, endpoint, key, reuse), base, key, reuse, mode)
                                },
                            )
                        }
                    }

                    FirstQuestion(questions)

                    if (selected != null && endpoint?.toString() == selected.address) {
                        HermesButton(
                            text = stringResource(R.string.parity_start_remove_setup),
                            onClick = { confirmForget = true },
                            style = HermesButtonStyle.Text,
                            destructive = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
    if (showStandaloneSheet && standaloneLauncher != null) {
        StandaloneRuntimeEntrySheet(
            dashboard = dashboard,
            launcher = standaloneLauncher,
            alreadyInProviderSetup = true,
            onDismiss = { showStandaloneSheet = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PhoneModelPicker(
    services: ServiceAvailability,
    target: ServiceTarget,
    model: String,
    usable: Boolean,
    onChange: (String) -> Unit,
    isCurrent: () -> Boolean = { true },
    discover: suspend () -> List<String>,
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val state = rememberServiceState(services, target)
    val retry = rememberServerRetryHint(state.retryAtMs)
    val admitted = services.shouldCheck(target, manual = true)
    var request by remember(services, target) { mutableStateOf<Job?>(null) }
    var models by remember(services, target) { mutableStateOf(emptyList<String>()) }
    var result by remember(services, target) { mutableStateOf<PhoneCatalogResult?>(null) }
    val displayedRequest = request
    DisposableEffect(services, target) { onDispose { request?.cancel() } }
    val denied = state.issue == ServiceIssue.AUTHENTICATION || state.issue == ServiceIssue.PERMISSION
    val visibleChoices = if (denied) emptyList() else models
    LaunchedEffect(services, target, state.issue) {
        if (denied) {
            models = emptyList()
            result = null
        }
    }
    val cardShape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(scheme.surfaceContainerLow, cardShape)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.parity_start_default_model),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
            HermesButton(
                text =
                    when {
                        request != null -> stringResource(R.string.parity_start_cancel_list)
                        !admitted && retry != null -> retry
                        visibleChoices.isNotEmpty() -> stringResource(R.string.parity_start_refresh_list)
                        else -> stringResource(R.string.parity_start_fetch_list)
                    },
                onClick = read@{
                    if (request !== displayedRequest) return@read
                    focus.clearFocus()
                    if (displayedRequest != null) {
                        displayedRequest.cancel()
                        request = null
                        result = null
                    } else if (usable && isCurrent() && services.shouldCheck(target, manual = true)) {
                        val route = services.routeEpoch
                        result = null
                        request =
                            scope.launch(start = CoroutineStart.LAZY) {
                                try {
                                    val outcome = readPhoneCatalog(services, target, route, isCurrent, discover) ?: return@launch
                                    ensureActive()
                                    if (request !== coroutineContext.job || !isCurrent()) return@launch
                                    models = outcome.choicesAfter(models)
                                    result = outcome
                                } finally {
                                    if (request === coroutineContext.job) request = null
                                }
                            }
                        request?.start()
                    }
                },
                style = HermesButtonStyle.Tonal,
                enabled = request != null || (usable && admitted),
                modifier = Modifier.testTag("local-discover"),
            )
        }
        LocalModelChoice(model, visibleChoices, request != null) { next ->
            if (isCurrent()) onChange(next)
        }
        val invalidModel = model.isNotBlank() && !PhoneProtocol.modelId.matches(model.trim())
        val description =
            phoneModelPickerHint(
                context = context,
                loading = request != null,
                issue = state.issue,
                usable = usable,
                model = model,
                result = if (denied) catalogProblem(context, state.issue, locale) else result?.message(context, locale),
                locale = locale,
            )
        when {
            invalidModel -> {
                Text(
                    text = stringResource(R.string.parity_start_invalid_model),
                    modifier = Modifier.testTag("local-requirement"),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.error,
                )
            }
            description != null -> {
                Text(
                    text = description,
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

internal fun phoneStartupStatusNote(
    phase: PhoneStartupPhase,
    resuming: Boolean,
    readyForChat: Boolean,
    locale: HermesLocale,
    context: Context,
): String =
    if (!readyForChat && phase == PhoneStartupPhase.UNPACK && !resuming) {
        context.forHermesLocale(locale).resources.getString(R.string.grants_phone_first_run_note)
    } else {
        ""
    }

@Composable
internal fun PhoneStartupStatus(
    phase: PhoneStartupPhase,
    resuming: Boolean = false,
    readyForChat: Boolean = false,
    onEnterChat: (() -> Unit)? = null,
    cancel: () -> Unit,
) {
    val colors = HermesDesign.colors
    val dimens = HermesDesign.dimens
    val space = dimens.spacing
    val sizes = dimens.sizes
    val styles = HermesDesign.typography
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val headline =
        when {
            readyForChat ->
                context.forHermesLocale(locale).resources.getString(R.string.grants_phone_local_ready)
            resuming && phase != PhoneStartupPhase.UNPACK && phase != PhoneStartupPhase.CANCEL ->
                stringResource(R.string.parity_start_opening_local_chat)
            else -> phase.label(locale)
        }
    val note = phoneStartupStatusNote(phase, resuming, readyForChat, locale, context)
    val showCancel = phase.canCancel || readyForChat
    val showEnter = readyForChat && onEnterChat != null

    Surface(
        shape = HermesDesign.shapes.large,
        color = colors.surfaceContainerLow,
    ) {
        val hGap = space.sm
        val actionGap = space.xs
        val vGap = space.xs
        val minRowHeight = sizes.minTouchTarget
        Layout(
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(space.xxs)) {
                    Text(
                        headline,
                        Modifier
                            .testTag("local-stage-${phase.name.lowercase()}")
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        style = styles.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (readyForChat) colors.primary else colors.onSurface,
                    )
                    if (note.isNotBlank()) {
                        Text(
                            note,
                            Modifier.testTag("local-progress-note"),
                            style = styles.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (showCancel) {
                    TextButton(
                        onClick = cancel,
                        contentPadding = PaddingValues(horizontal = space.sm, vertical = space.xs),
                        colors =
                            ButtonDefaults.textButtonColors(
                                contentColor = if (readyForChat) colors.onSurfaceVariant else colors.primary,
                            ),
                        modifier = Modifier.heightIn(min = minRowHeight).testTag("local-cancel"),
                    ) {
                        Text(
                            when {
                                readyForChat -> stringResource(R.string.parity_start_back_setup)
                                phase == PhoneStartupPhase.BIND -> stringResource(R.string.parity_start_cancel_list)
                                else -> stringResource(R.string.parity_start_cancel)
                            },
                            style = styles.labelLarge,
                        )
                    }
                }
                if (showEnter) {
                    Button(
                        onClick = onEnterChat,
                        contentPadding = PaddingValues(horizontal = space.md, vertical = space.xs),
                        colors =
                            ButtonDefaults.buttonColors(
                                containerColor = colors.primary,
                                contentColor = colors.onPrimary,
                            ),
                        modifier = Modifier.heightIn(min = minRowHeight).testTag("local-status-enter"),
                    ) {
                        Text(stringResource(R.string.parity_start_open_chat), style = styles.labelLarge)
                    }
                }
            },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag("local-progress")
                    .padding(horizontal = space.lg, vertical = space.sm),
        ) { measurables, constraints ->
            val gapPx = hGap.roundToPx()
            val actionGapPx = actionGap.roundToPx()
            val wrapGapPx = vGap.roundToPx()
            val minHeightPx = minRowHeight.roundToPx()
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            var nextIdx = 1
            val cancelPlaceable = if (showCancel) measurables[nextIdx++].measure(loose) else null
            val enterPlaceable = if (showEnter) measurables[nextIdx].measure(loose) else null
            val actionsInline =
                cancelPlaceable == null ||
                    enterPlaceable == null ||
                    cancelPlaceable.width + actionGapPx + enterPlaceable.width <= constraints.maxWidth
            val actionsWidth =
                when {
                    cancelPlaceable != null && enterPlaceable != null ->
                        if (actionsInline) {
                            cancelPlaceable.width + actionGapPx + enterPlaceable.width
                        } else {
                            maxOf(cancelPlaceable.width, enterPlaceable.width)
                        }
                    cancelPlaceable != null -> cancelPlaceable.width
                    enterPlaceable != null -> enterPlaceable.width
                    else -> 0
                }
            val actionsHeight =
                when {
                    cancelPlaceable != null && enterPlaceable != null ->
                        if (actionsInline) {
                            maxOf(cancelPlaceable.height, enterPlaceable.height)
                        } else {
                            enterPlaceable.height + wrapGapPx + cancelPlaceable.height
                        }
                    cancelPlaceable != null -> cancelPlaceable.height
                    enterPlaceable != null -> enterPlaceable.height
                    else -> 0
                }
            val hasActions = actionsWidth > 0
            val textNeeded = measurables[0].maxIntrinsicWidth(constraints.maxHeight)

            fun androidx.compose.ui.layout.Placeable.PlacementScope.placeActions(
                topY: Int,
                rowHeight: Int,
            ) {
                if (cancelPlaceable != null && enterPlaceable != null) {
                    if (actionsInline) {
                        val startX = (constraints.maxWidth - actionsWidth).coerceAtLeast(0)
                        cancelPlaceable.placeRelative(startX, topY + (rowHeight - cancelPlaceable.height) / 2)
                        enterPlaceable.placeRelative(
                            startX + cancelPlaceable.width + actionGapPx,
                            topY + (rowHeight - enterPlaceable.height) / 2,
                        )
                    } else {
                        enterPlaceable.placeRelative((constraints.maxWidth - enterPlaceable.width).coerceAtLeast(0), topY)
                        cancelPlaceable.placeRelative(
                            (constraints.maxWidth - cancelPlaceable.width).coerceAtLeast(0),
                            topY + enterPlaceable.height + wrapGapPx,
                        )
                    }
                } else {
                    val only = cancelPlaceable ?: enterPlaceable ?: return
                    only.placeRelative((constraints.maxWidth - only.width).coerceAtLeast(0), topY + (rowHeight - only.height) / 2)
                }
            }

            if (!hasActions || (actionsInline && textNeeded + gapPx + actionsWidth <= constraints.maxWidth)) {
                val textMaxWidth = if (hasActions) (constraints.maxWidth - actionsWidth - gapPx).coerceAtLeast(0) else constraints.maxWidth
                val textPlaceable = measurables[0].measure(loose.copy(minWidth = textMaxWidth, maxWidth = textMaxWidth))
                val height = maxOf(minHeightPx, textPlaceable.height, actionsHeight)
                layout(constraints.maxWidth, height) {
                    textPlaceable.placeRelative(0, (height - textPlaceable.height) / 2)
                    if (hasActions) placeActions(0, height)
                }
            } else {
                val fullWidth = constraints.copy(minWidth = constraints.maxWidth, maxWidth = constraints.maxWidth, minHeight = 0)
                val textPlaceable = measurables[0].measure(fullWidth)
                val height = maxOf(minHeightPx, textPlaceable.height + wrapGapPx + actionsHeight)
                layout(constraints.maxWidth, height) {
                    textPlaceable.placeRelative(0, 0)
                    placeActions(textPlaceable.height + wrapGapPx, actionsHeight)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneEntrySurface(
    standalone: Boolean,
    showAbout: Boolean,
    leave: () -> Unit,
    links: ProjectLinks = rememberProjectLinks(),
    handleBack: Boolean = true,
    scrollContent: Boolean = true,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable (openAbout: (() -> Unit)?) -> Unit,
) {
    if (standalone) {
        var about by androidx.compose.runtime.saveable
            .rememberSaveable { mutableStateOf(false) }
        if (about) {
            Box(
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .displayCutoutPadding(),
            ) {
                AboutHermes(onBack = { about = false }, signedIn = false, links = links)
            }
            return
        }
        BackHandler(enabled = handleBack, onBack = leave)
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Box(
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .displayCutoutPadding()
                    .imePadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(Modifier.widthIn(max = 584.dp).fillMaxSize()) {
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .then(if (scrollContent) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                            .then(if (footer == null) Modifier.navigationBarsPadding() else Modifier)
                            .padding(bottom = 8.dp),
                    ) {
                        content { if (showAbout) about = true }
                    }
                    if (footer != null) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surface)
                                .navigationBarsPadding(),
                        ) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                            Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                                footer()
                            }
                        }
                    }
                }
            }
        }
    } else {
        ModalBottomSheet(
            onDismissRequest = leave,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
        ) {
            Column(Modifier.fillMaxWidth().imePadding()) {
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .then(if (footer == null) Modifier.navigationBarsPadding() else Modifier),
                ) {
                    content(null)
                }
                if (footer != null) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                            .navigationBarsPadding(),
                    ) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                            footer()
                        }
                    }
                }
            }
        }
    }
}

/**
 * Deterministic preview/gallery wrapper rendering the exact same Local Setup layout
 * (`ConnectionHeader` + Card 1 + Card 2 + sticky bottom CTA) without requiring IPC bind.
 */
@Composable
internal fun PhoneLocalSetupPreview(
    initialAuthTab: Int = 0,
    initialForm: PhoneSetupForm = PhoneSetupForm().pickTemplate(PhoneProtocol.OLLAMA),
    savedProfiles: List<SavedService> = emptyList(),
    onSwitchRemote: () -> Unit = {},
    onStart: () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val cardShape = RoundedCornerShape(16.dp)
    val fieldShape = RoundedCornerShape(14.dp)
    val services = rememberPublicServices()
    var secret by remember { mutableStateOf("") }
    val key = secret.trim()
    var form by remember { mutableStateOf(initialForm) }
    var authTab by remember { mutableIntStateOf(initialAuthTab) }
    val endpoint = PhoneProtocol.endpoint(form.base)
    val selected = savedProfiles.firstOrNull { it.id == form.active }
    val account = selected?.account
    val reuse = phoneCanReuseKey(selected, endpoint, key)
    val knownServiceLabel =
        localServiceTemplates
            .firstOrNull { it.baseUrl == endpoint?.toString() }
            ?.displayLabel(context, locale)
    val name =
        form.label.trim().ifEmpty {
            knownServiceLabel ?: endpoint?.let(PhoneProtocol::label) ?: customServiceName(locale)
        }
    val missing = phoneAddressProblem(endpoint, key, reuse, locale)
    val catalog =
        remember(form.active, endpoint, form.mode, account) {
            account?.serviceTarget(ServiceAction.DISCOVER) ?: catalogTarget(form.active, endpoint, form.mode)
        }
    val savedAccounts =
        remember(savedProfiles) {
            buildMap<AccountProvider, SavedService> {
                savedProfiles.forEach { item ->
                    val provider = item.account ?: return@forEach
                    putIfAbsent(provider, item)
                }
            }
        }
    PhoneEntrySurface(
        standalone = true,
        showAbout = true,
        leave = onSwitchRemote,
        footer = {
            Button(
                onClick = onStart,
                enabled = (authTab == 0 || account != null) && phoneStartRequirement(missing, form.model, locale = locale) == null,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("local-start"),
            ) {
                Text(
                    stringResource(R.string.parity_start_launch),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    ) { openAbout ->
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ConnectionHeader(local = true, enabled = true, onAbout = openAbout, switch = onSwitchRemote)
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(scheme.surfaceContainerLow, cardShape)
                        .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.parity_start_local_auth),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
                HermesSegmentedControl(
                    options =
                        listOf(
                            stringResource(R.string.parity_start_api_key),
                            stringResource(R.string.parity_start_subscription),
                        ),
                    selectedIndex = authTab,
                    onSelect = { authTab = it },
                    modifier = Modifier.fillMaxWidth().testTag("local-auth-mode"),
                )
                if (authTab == 0) {
                    ServiceChoice(
                        savedProfiles.filter { it.account == null },
                        form.active,
                        name,
                        choose = { form = form.pickSaved(it) },
                        create = { addr ->
                            val mode = localServiceTemplates.firstOrNull { it.baseUrl == addr }?.apiMode
                            form = form.pickTemplate(addr, mode)
                        },
                        customize = { form = form.toggleDetails() },
                    )
                    PhoneLocalApiKeyField(
                        value = secret,
                        onValueChange = { secret = it },
                        reuse = reuse,
                        shape = fieldShape,
                    )
                } else {
                    PhoneAccountProviderList(
                        selected = account,
                        savedAccounts = savedAccounts,
                        onSelectSaved = { form = form.pickSaved(it) },
                        onAuthorize = {},
                    )
                }
            }
            if (authTab == 0 || account != null) {
                PhoneModelPicker(
                    services = services,
                    target = catalog,
                    model = form.model,
                    usable = missing == null && (authTab == 0 || account != null),
                    onChange = { form = form.editModel(it) },
                    discover = { emptyList() },
                )
            }
        }
    }
}

@Composable
internal fun PhoneLocalApiKeyField(
    value: String,
    onValueChange: (String) -> Unit,
    reuse: Boolean,
    shape: RoundedCornerShape,
    isError: Boolean = false,
    supportingText: (@Composable () -> Unit)? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValueChange(sanitizeSingleLineSecretInput(it)) },
        singleLine = true,
        label = {
            Text(stringResource(if (reuse) R.string.parity_start_saved_key else R.string.parity_start_api_key))
        },
        isError = isError,
        supportingText = supportingText,
        shape = shape,
        visualTransformation = PasswordVisualTransformation(),
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag("local-key")
                .semantics { password() }
                .blockSecretCopyCut(),
        keyboardOptions =
            KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
    )
}
