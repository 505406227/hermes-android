package app.hermes.android

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** A destination opened by the user. Reading any topic is independent of automatic cue settings. */
@Composable
internal fun OnboardingFlowScreen(
    store: OnboardingStore,
    activeBot: String?,
    availableBots: List<Pair<String, String>>,
    @StringRes exampleIssue: Int?,
    onUseExample: (String) -> Int?,
    onSelectBot: (String) -> Boolean,
    onManageBot: () -> String?,
    onOpen: (ParityRoute) -> Unit,
    onSwitchServer: () -> Unit,
    onRefreshBots: suspend () -> Unit,
    onReadProgress: (suspend () -> Int)?,
    onClose: () -> Unit,
    services: ServiceAvailability? = null,
    exampleDestination: ExampleDestination? = null,
) {
    val settings by store.state.collectAsState()
    var showTips by rememberSaveable { mutableStateOf(false) }
    var showNotes by rememberSaveable { mutableStateOf(false) }
    var showBots by rememberSaveable { mutableStateOf(false) }
    var showFirstLaunchPermissions by rememberSaveable { mutableStateOf(false) }
    var problem by remember(activeBot, availableBots) { mutableStateOf<Int?>(null) }
    var managementIssue by remember(exampleDestination) { mutableStateOf<String?>(null) }
    val dims = HermesDesign.dimens
    ProfileSettingsLayout(title = stringResource(R.string.parity_start_guide), onBack = onClose) {
        Column(
            Modifier.fillMaxWidth().testTag("usage-help"),
            verticalArrangement = Arrangement.spacedBy(dims.spacing.sm),
        ) {
            GuideTopic(
                stringResource(R.string.parity_start_first),
                stringResource(R.string.parity_start_first_hint),
            )
            InterfacePresetRow()
            if (activeBot == null || problem != null) {
                GuideReadAction(
                    services = services,
                    targets = services?.let { listOf(it.rest("/api/profiles"), it.rest("/api/profiles/active")) }.orEmpty(),
                    label = stringResource(R.string.parity_start_refresh),
                    waiting = stringResource(R.string.parity_start_refreshing),
                    failure = R.string.parity_start_refresh_failed,
                    initial = if (activeBot == null) R.string.parity_start_wait else null,
                ) {
                    onRefreshBots()
                    problem = null
                    R.string.parity_start_refreshed
                }
            }
            if (availableBots.isNotEmpty()) {
                ProfileSettingsRow(
                    title =
                        stringResource(
                            if (showBots) R.string.parity_start_hide_bots else R.string.parity_start_choose_bot,
                        ),
                    supportingContent = {
                        activeBot?.let { GuideBotDetail(stringResource(R.string.parity_start_active, guideName(it))) }
                    },
                    showChevron = false,
                    onClick = { showBots = !showBots },
                )
                if (showBots) {
                    SettingsSegmentedGroup {
                        availableBots.forEachIndexed { index, (profile, label) ->
                            ProfileSettingsRow(
                                title = label,
                                supportingContent = { if (label != profile) GuideBotDetail(profile) },
                                index = index,
                                count = availableBots.size,
                                onClick = {
                                    if (!onSelectBot(profile)) problem = R.string.parity_start_unavailable
                                },
                            )
                        }
                    }
                }
            }
            problem?.let { ContextualHelp(stringResource(it), onDismiss = { problem = null }) }
            if (activeBot != null) {
                if (availableBots.isEmpty()) {
                    ContextualHelp(stringResource(R.string.parity_start_no_bots))
                } else {
                    GuideExamples(activeBot, exampleDestination, exampleIssue, onUseExample)
                }
                SettingsSectionHeader(stringResource(R.string.parity_start_connection))
                SettingsSegmentedGroup {
                    ProfileSettingsRow(stringResource(R.string.parity_start_providers), index = 0, count = 3) {
                        onOpen(ParityRoute.Providers)
                    }
                    ProfileSettingsRow(stringResource(R.string.parity_start_manage), index = 1, count = 3) {
                        managementIssue = onManageBot()
                    }
                    ProfileSettingsRow(stringResource(R.string.parity_setup_grants), index = 2, count = 3) {
                        onOpen(ParityRoute.MobileGrants)
                    }
                }
            }
            managementIssue?.let { issue ->
                val notice = remember { BringIntoViewRequester() }
                ContextualHelp(
                    if (issue == CHANGED_ROUTE_OWNER) stringResource(R.string.parity_guide_access_changed) else issue,
                    modifier = Modifier.bringIntoViewRequester(notice),
                    textModifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    onDismiss = { managementIssue = null },
                )
                LaunchedEffect(issue) {
                    withFrameNanos { }
                    notice.bringIntoView()
                }
            }
            ProfileSettingsRow(stringResource(R.string.parity_start_switch), onClick = onSwitchServer)
            ProfileSettingsRow(stringResource(R.string.parity_start_theme)) {
                onOpen(ParityRoute.ThemeGallery)
            }
            ProfileSettingsRow(
                title = "功能与系统权限",
                supportingContent = { GuideBotDetail("查看并按需开启常用、系统专属与健康权限") },
                onClick = { showFirstLaunchPermissions = true },
            )
        }

        if (showFirstLaunchPermissions) {
            FirstLaunchSetupDialog(
                store = store,
                onDismiss = { showFirstLaunchPermissions = false },
                onOpenBotGrants =
                    if (activeBot != null) {
                        {
                            showFirstLaunchPermissions = false
                            onOpen(ParityRoute.MobileGrants)
                        }
                    } else {
                        null
                    },
                isReviewMode = true,
            )
        }

        SettingsControlSection(stringResource(R.string.parity_start_tips)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = dims.sizes.minTouchTarget)
                    .testTag("guide-enabled")
                    .toggleable(value = settings.hintsEnabled, role = Role.Switch, onValueChange = store::setHintsEnabled),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.parity_start_gestures),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(
                    checked = settings.hintsEnabled,
                    onCheckedChange = null,
                    colors = hermesSwitchColors(LocalPalette.current),
                )
            }
            TextButton(onClick = { showTips = !showTips }) {
                Text(
                    stringResource(
                        if (showTips) R.string.parity_start_hide_tips else R.string.parity_start_review_tips,
                    ),
                )
            }
            if (showTips) {
                QuickStartGuide()
                GuideTopic(
                    stringResource(R.string.parity_start_read),
                    stringResource(R.string.parity_start_read_hint),
                )
                val sideHint =
                    if (LocalLayoutDirection.current == LayoutDirection.Rtl) {
                        R.string.parity_start_activity_rtl
                    } else {
                        R.string.parity_start_activity_hint
                    }
                GuideTopic(stringResource(R.string.parity_start_activity), stringResource(sideHint))
                GuideTopic(
                    stringResource(R.string.parity_start_review),
                    stringResource(R.string.parity_start_review_hint),
                )
                GuideTopic(
                    stringResource(R.string.parity_start_approval),
                    stringResource(R.string.parity_start_approval_hint),
                )
                GuideTopic(
                    stringResource(R.string.parity_start_queue),
                    stringResource(R.string.parity_start_queue_hint),
                )
                GuideTopic(
                    stringResource(R.string.parity_start_group),
                    stringResource(R.string.parity_start_group_hint),
                )
                GuideTopic(
                    stringResource(R.string.parity_start_commands),
                    stringResource(R.string.parity_start_commands_hint),
                )
            }
        }

        ProfileSettingsRow(
            title =
                stringResource(
                    if (showNotes) R.string.parity_start_hide_notes else R.string.parity_start_show_notes,
                ),
            value = "Hermes Android ${BuildConfig.VERSION_NAME}",
            showChevron = false,
            onClick = {
                showNotes = !showNotes
                if (showNotes) store.markWhatsNewSeen(BuildConfig.VERSION_CODE)
            },
        )
        if (showNotes) {
            GuideTopic(
                stringResource(R.string.parity_start_direct),
                stringResource(R.string.parity_start_direct_hint),
            )
            GuideTopic(
                stringResource(R.string.parity_start_look),
                stringResource(R.string.parity_start_look_hint),
            )
        }
        if (onReadProgress != null) {
            GuideReadAction(
                services = services,
                targets = services?.let { listOf(it.socket("default"), it.rpc("onboarding.state", "default")) }.orEmpty(),
                label = stringResource(R.string.parity_start_progress),
                waiting = stringResource(R.string.parity_start_reading),
                failure = R.string.parity_start_read_failed,
                read = onReadProgress,
            )
        }
    }
}

private class ExampleFailure(
    val idea: String,
    @param:StringRes val message: Int,
)

@Composable
private fun guideName(name: String): String =
    if (LocalHermesLocale.current.isRtl) {
        android.text.BidiFormatter
            .getInstance(true)
            .unicodeWrap(name)
    } else {
        name
    }

@Composable
private fun GuideBotDetail(text: String) {
    Text(
        text,
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun GuideExamples(
    bot: String,
    destination: ExampleDestination?,
    @StringRes issue: Int?,
    onUseExample: (String) -> Int?,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    // A renamed Bot still owns the same draft. Two unrelated destinations can share a label.
    val name = guideName(bot)
    val owner = destination ?: bot
    var failure by remember(owner, issue) { mutableStateOf<ExampleFailure?>(null) }
    var applied by remember(owner) { mutableStateOf(false) }
    ProfileSettingsRow(
        title =
            stringResource(
                if (expanded) R.string.parity_start_hide_example else R.string.parity_start_example,
            ),
        supportingContent = { GuideBotDetail(stringResource(R.string.parity_start_example_hint, name)) },
        showChevron = false,
        onClick = { expanded = !expanded },
    )
    if (expanded) {
        if (issue != null) {
            ContextualHelp(stringResource(issue))
        } else {
            val locale = LocalHermesLocale.current
            val ideas = OnboardingDefaults.starterIdeas
            // A queued accessibility action must not add a draft from an earlier language or visit.
            val currentExamples = remember(owner, locale) { mutableStateOf(true) }
            DisposableEffect(currentExamples) { onDispose { currentExamples.value = false } }
            ideas.forEach { example ->
                val exampleTitle = stringResource(example.titleRes)
                val examplePrompt = stringResource(example.promptRes)
                val addDescription = stringResource(R.string.parity_start_add_draft, exampleTitle, name)
                SettingsControlSection(exampleTitle) {
                    Text(examplePrompt, style = MaterialTheme.typography.bodyMedium)
                    val actions = remember { BringIntoViewRequester() }
                    Column(
                        Modifier.fillMaxWidth().bringIntoViewRequester(actions),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val problem = failure?.takeIf { it.idea == example.id }
                        if (problem != null) {
                            // An identical error from an explicit retry is a new status for TalkBack.
                            key(problem) {
                                ContextualHelp(
                                    stringResource(problem.message),
                                    textModifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    onDismiss = { failure = null },
                                )
                            }
                            LaunchedEffect(problem) {
                                withFrameNanos { }
                                actions.bringIntoView()
                            }
                        }
                        key(currentExamples, example.id) {
                            HermesButton(
                                text = stringResource(R.string.parity_start_draft),
                                modifier =
                                    Modifier.testTag("use-example-${example.id}").semantics {
                                        contentDescription = addDescription
                                    },
                                style = HermesButtonStyle.Tonal,
                                maxLines = Int.MAX_VALUE,
                                centerWrappedLabel = true,
                                enabled = !applied,
                                onClick = {
                                    if (currentExamples.value && !applied) {
                                        val message = onUseExample(examplePrompt)
                                        applied = message == null
                                        failure = message?.let { ExampleFailure(example.id, it) }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideTopic(
    title: String,
    body: String,
) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun GuideReadAction(
    services: ServiceAvailability?,
    targets: List<ServiceTarget>,
    label: String,
    waiting: String,
    @StringRes failure: Int,
    @StringRes initial: Int? = null,
    read: suspend () -> Int,
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf(initial) }
    val states = if (services == null) emptyList() else targets.map { rememberServiceState(services, it) }
    val issue = states.firstNotNullOfOrNull { it.issue }
    val canRead = services == null || targets.all { services.shouldCheck(it, manual = true) }
    Column {
        val message = guidanceReadKey(issue) ?: feedback
        message?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        TextButton(
            enabled = !loading && canRead,
            onClick = {
                if (!loading && (services == null || targets.all { services.shouldCheck(it, manual = true) })) {
                    loading = true
                    scope.launch {
                        try {
                            feedback = read()
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            feedback = failure
                        } finally {
                            loading = false
                        }
                    }
                }
            },
        ) { Text(if (loading) waiting else label) }
    }
}

internal fun guidanceReadProblem(
    resources: Resources,
    issue: ServiceIssue?,
): String? = guidanceReadKey(issue)?.let(resources::getString)

@StringRes
internal fun guidanceReadKey(issue: ServiceIssue?): Int? =
    when (issue) {
        null -> null
        ServiceIssue.OFFLINE -> R.string.parity_guide_offline
        ServiceIssue.APP_RESTRICTED -> R.string.parity_guide_app_restricted
        ServiceIssue.CAPTIVE_PORTAL -> R.string.parity_guide_captive_portal
        ServiceIssue.DNS -> R.string.parity_guide_dns
        ServiceIssue.CONNECTION -> R.string.parity_guide_connection
        ServiceIssue.TLS -> R.string.parity_guide_tls
        ServiceIssue.TIMEOUT -> R.string.parity_guide_timeout
        ServiceIssue.INTERRUPTED -> R.string.parity_guide_interrupted
        ServiceIssue.AUTHENTICATION -> R.string.parity_guide_authentication
        ServiceIssue.PERMISSION -> R.string.parity_guide_permission
        ServiceIssue.RATE_LIMITED -> R.string.parity_guide_rate_limited
        ServiceIssue.GATEWAY_STOPPED -> R.string.parity_guide_gateway_stopped
        ServiceIssue.SERVER -> R.string.parity_guide_server
        ServiceIssue.UNSUPPORTED -> R.string.parity_guide_unsupported
        ServiceIssue.REJECTED -> R.string.parity_guide_rejected
        ServiceIssue.INVALID_RESPONSE -> R.string.parity_guide_invalid_response
    }
