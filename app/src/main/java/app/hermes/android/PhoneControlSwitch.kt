package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import java.util.UUID

internal data class PhoneControlSwitchState(
    val checked: Boolean,
    val subtitle: String,
    val grantActive: Boolean,
    val accessibilityEnabled: Boolean,
    val grantHealth: PhoneControlGrantHealth =
        if (grantActive) PhoneControlGrantHealth.FullActive else PhoneControlGrantHealth.Inactive,
)

internal data class PhoneControlResumeAction(
    val clearAwaiting: Boolean,
    val autoEnableNow: Boolean,
    val returnedWithoutAccessibility: Boolean,
)

internal fun computePhoneControlSwitchState(
    grantActive: Boolean,
    accessibilityEnabled: Boolean,
    returnedWithoutAccessibility: Boolean,
    grantHealth: PhoneControlGrantHealth =
        if (grantActive) PhoneControlGrantHealth.FullActive else PhoneControlGrantHealth.Inactive,
    activeScopedHint: Boolean = false,
    locale: HermesLocale = HermesLocale.ZH_CN,
): PhoneControlSwitchState =
    when {
        !accessibilityEnabled &&
            (
                grantHealth == PhoneControlGrantHealth.FullActive ||
                    grantHealth == PhoneControlGrantHealth.LegacyRestricted ||
                    returnedWithoutAccessibility
            ) ->
            PhoneControlSwitchState(
                checked = false,
                subtitle =
                    AppStrings.resolve(
                        locale,
                        if (grantHealth == PhoneControlGrantHealth.LegacyRestricted) {
                            AppStringKey.CONTROL_NEED_LIMITED
                        } else {
                            AppStringKey.CONTROL_NEED_ACCESS
                        },
                    ),
                grantActive = grantHealth == PhoneControlGrantHealth.FullActive,
                accessibilityEnabled = false,
                grantHealth = grantHealth,
            )
        grantHealth == PhoneControlGrantHealth.FullActive && accessibilityEnabled ->
            PhoneControlSwitchState(
                checked = true,
                subtitle = AppStrings.resolve(locale, AppStringKey.CONTROL_ACTIVE),
                grantActive = true,
                accessibilityEnabled = true,
                grantHealth = PhoneControlGrantHealth.FullActive,
            )
        grantHealth == PhoneControlGrantHealth.LegacyRestricted ->
            PhoneControlSwitchState(
                checked = false,
                subtitle =
                    if (activeScopedHint) {
                        AppStrings.resolve(locale, AppStringKey.CONTROL_LIMITED)
                    } else {
                        AppStrings.resolve(locale, AppStringKey.CONTROL_LEGACY)
                    },
                grantActive = false,
                accessibilityEnabled = accessibilityEnabled,
                grantHealth = PhoneControlGrantHealth.LegacyRestricted,
            )
        grantHealth == PhoneControlGrantHealth.StoppedByUser ->
            PhoneControlSwitchState(
                checked = false,
                subtitle = AppStrings.resolve(locale, AppStringKey.CONTROL_PAUSED),
                grantActive = false,
                accessibilityEnabled = accessibilityEnabled,
                grantHealth = PhoneControlGrantHealth.StoppedByUser,
            )
        else ->
            PhoneControlSwitchState(
                checked = false,
                subtitle = AppStrings.resolve(locale, AppStringKey.CONTROL_OFF),
                grantActive = false,
                accessibilityEnabled = accessibilityEnabled,
                grantHealth = PhoneControlGrantHealth.Inactive,
            )
    }

internal fun resolvePhoneControlResume(
    awaitingAccessibility: Boolean,
    accessibilityEnabled: Boolean,
    awaitingStartedAtWallMs: Long = 0L,
    nowWallMs: Long = 0L,
): PhoneControlResumeAction {
    if (!awaitingAccessibility) {
        return PhoneControlResumeAction(
            clearAwaiting = false,
            autoEnableNow = false,
            returnedWithoutAccessibility = false,
        )
    }
    val expired =
        awaitingStartedAtWallMs < 0L ||
            (
                awaitingStartedAtWallMs > 0L &&
                    (
                        nowWallMs <= 0L ||
                            nowWallMs < awaitingStartedAtWallMs ||
                            nowWallMs - awaitingStartedAtWallMs > AWAITING_ACCESSIBILITY_TTL_MS
                    )
            )
    return when {
        expired ->
            PhoneControlResumeAction(
                clearAwaiting = true,
                autoEnableNow = false,
                returnedWithoutAccessibility = false,
            )
        accessibilityEnabled ->
            PhoneControlResumeAction(
                clearAwaiting = true,
                autoEnableNow = true,
                returnedWithoutAccessibility = false,
            )
        else ->
            PhoneControlResumeAction(
                clearAwaiting = true,
                autoEnableNow = false,
                returnedWithoutAccessibility = true,
            )
    }
}

internal const val AWAITING_ACCESSIBILITY_TTL_MS: Long = 5L * 60L * 1_000L

internal fun buildUnifiedPhoneControlGrant(
    subject: MobileGrantSubject,
    nowWallMs: Long = System.currentTimeMillis(),
    grantId: String = UUID.randomUUID().toString(),
): MobileCapabilityGrant =
    MobileCapabilityGrant(
        grantId = grantId,
        subject = subject,
        capability = MobileCapability.DEVICE_EXECUTION,
        allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
        dataScope =
            MobileDataScope(
                screenReadAll = true,
                screenControlAll = true,
                allowSelfAppControl = true,
                allowSystemUiControl = false,
                screenAllowTextInput = true,
            ),
        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        allowBackground = false,
        allowScreenLocked = false,
        createdAtWallMs = nowWallMs,
    )

internal fun hasActivePhoneControlGrant(
    store: MobileGrantStore,
    subjects: List<MobileGrantSubject>,
    nowWallMs: Long = System.currentTimeMillis(),
    primarySubject: MobileGrantSubject? = null,
): Boolean =
    evaluateScreenControlHealth(
        store = store,
        subjects = subjects,
        nowWallMs = nowWallMs,
        primarySubject = primarySubject,
    ).health == PhoneControlGrantHealth.FullActive

internal fun enableUnifiedPhoneControl(
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator,
    primarySubject: MobileGrantSubject,
    allSubjects: List<MobileGrantSubject>,
    nowWallMs: Long = System.currentTimeMillis(),
    grantId: String = UUID.randomUUID().toString(),
    onClearStopped: (MobileCapabilityGrant, GuideGrant) -> Unit = { _, _ -> },
    onSync: (MobileCapabilityGrant, GuideGrant) -> Unit = { _, _ -> },
): Pair<MobileCapabilityGrant, GuideGrant> {
    val distinctSubjects = (allSubjects + primarySubject).distinctBy { it.storageKey() }
    for (subject in distinctSubjects) {
        coordinator.revokeCapability(subject, MobileCapability.DEVICE_EXECUTION, nowWallMs)
    }
    val grant = buildUnifiedPhoneControlGrant(primarySubject, nowWallMs = nowWallMs, grantId = grantId)
    val saved = coordinator.updateGrant(grant, nowWallMs).first
    val guide = requireNotNull(GuideGrant.fromMobileGrant(saved, nowWallMs = nowWallMs))
    onClearStopped(saved, guide)
    onSync(saved, guide)
    return saved to guide
}

internal fun disableUnifiedPhoneControl(
    coordinator: MobileExecutionCoordinator,
    allSubjects: List<MobileGrantSubject>,
    nowWallMs: Long = System.currentTimeMillis(),
    onClearAutonomous: () -> Unit = {},
    onFinishService: () -> Unit = {},
) {
    val distinctSubjects = allSubjects.distinctBy { it.storageKey() }
    for (subject in distinctSubjects) {
        coordinator.revokeCapability(subject, MobileCapability.DEVICE_EXECUTION, nowWallMs)
    }
    onFinishService()
    onClearAutonomous()
}

/**
 * Single inline matte toggle for `允许操控手机` — zero extra sub-page, zero popup modal,
 * zero confirmation dialog, and zero V2 pairing prerequisite.
 */
@Composable
internal fun InlinePhoneControlSwitchRow(
    profile: String? = null,
    profileLabel: String? = null,
    store: MobileGrantStore? = null,
    coordinator: MobileExecutionCoordinator? = null,
    primarySubjectOverride: MobileGrantSubject? = null,
    allSubjectsOverride: List<MobileGrantSubject>? = null,
    index: Int = 0,
    count: Int = 1,
    wrappedInCard: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape: Shape? = null,
    leadingIcon: HermesIcon? = null,
    /** Test/capture-only override; production callers always leave this null. */
    accessibilityEnabledOverride: Boolean? = null,
    activeTaskId: String? = null,
    activeSessionId: String? = null,
    modifier: Modifier = Modifier,
    onPolicyChanged: () -> Unit = {},
) {
    // Anti-self-escalation guard: block automated self-app reads/clicks wherever this switch is mounted.
    SelfAppControlGuard.ProtectScreen()

    val context = LocalContext.current
    val account = DashboardSessions.get(context).account
    val effectiveProfile =
        profile?.trim()?.takeIf(String::isNotEmpty)
            ?: primarySubjectOverride?.botProfile?.trim()?.takeIf(String::isNotEmpty)
            ?: account
                ?.api
                ?.nativeGateway
                ?.currentProfile
                ?.trim()
                ?.takeIf(String::isNotEmpty)
    val effectiveStore = store ?: remember(context) { MobileGrantStore.forContext(context) }
    val effectiveCoordinator = coordinator ?: remember(effectiveStore) { MobileExecutionCoordinator(effectiveStore) }
    val resume = rememberProfileResumeRevision()
    val regRevision by MobileRegistration.revision.collectAsState()
    var grantRevision by remember(effectiveStore) { mutableIntStateOf(0) }

    val dashboard = DashboardSessions.get(context)
    val credentialRevision = dashboard.credentialRevision
    val canUseAccount =
        account != null &&
            effectiveProfile != null &&
            account.api.hasSession()
    val primarySubject =
        remember(context, account, effectiveProfile, regRevision, primarySubjectOverride, canUseAccount, resume) {
            primarySubjectOverride
                ?: if (account != null && effectiveProfile != null && canUseAccount) {
                    resolveScreenControlGrantSubject(context, account.api, account, effectiveProfile)
                } else {
                    null
                }
        }
    val previewOnly = accessibilityEnabledOverride != null

    fun liveDevices(): List<MobileGrantSubject> {
        if (previewOnly || primarySubject == null || dashboard.credentialRevision != credentialRevision) return emptyList()
        val current = dashboard.account ?: return emptyList()
        if (current !== account || !current.api.hasSession()) return emptyList()
        val bot =
            profile?.trim()?.takeIf(String::isNotEmpty) ?: current.api.nativeGateway.currentProfile
                ?.trim()
        if (bot != primarySubject.botProfile) return emptyList()
        val devices = resolveAllScreenControlGrantSubjects(context, current.api, current, bot)
        return if (devices.firstOrNull()?.matches(primarySubject) == true) devices else emptyList()
    }

    // A grant detail screen may still hold the previous account's subject. Only the live pair is writable.
    val allSubjects =
        remember(account, primarySubject, regRevision, credentialRevision, resume, previewOnly, allSubjectsOverride, canUseAccount) {
            if (previewOnly) allSubjectsOverride ?: listOfNotNull(primarySubject) else liveDevices()
        }
    val stoppedRevision = PhoneAssistService.stoppedAutonomousRevision

    fun review(devices: List<MobileGrantSubject>): String? {
        if (previewOnly || primarySubject == null) return null
        return effectiveStore.phoneControlReviewKey(primarySubject, devices) { grant ->
            val guide = GuideGrant.fromMobileGrant(grant)
            guide != null && isScreenControlGrantStopped(grant.subject.accountIdentity, grant.subject.botProfile, grant, guide)
        }
    }

    val owner =
        remember(effectiveStore, primarySubject, allSubjects, grantRevision, resume, previewOnly, stoppedRevision) {
            review(allSubjects)
        }
    val canControl = owner != null || previewOnly && primarySubject != null
    val settingsReturn = rememberPhoneControlReturn(owner, credentialRevision)

    fun stillCurrent(): Boolean {
        if (owner == null) return false
        PhoneAssistService.initStoppedAutonomousStore(context)
        return review(liveDevices()) == owner
    }

    DisposableEffect(effectiveStore) {
        val handle =
            effectiveStore.addListener {
                grantRevision++
            }
        onDispose { handle.close() }
    }

    val accessibilityEnabled =
        accessibilityEnabledOverride ?: rememberPhoneAssistEnabled(resume)
    val stopAccountId = account?.storage?.identity
    val stoppedLoaded = PhoneAssistService.isStoppedAutonomousLoaded
    LaunchedEffect(context) {
        PhoneAssistService.initStoppedAutonomousStore(context)
    }
    val healthEvaluation =
        remember(
            effectiveStore,
            primarySubject,
            allSubjects,
            stopAccountId,
            effectiveProfile,
            grantRevision,
            stoppedRevision,
            stoppedLoaded,
            resume,
            activeTaskId,
            activeSessionId,
        ) {
            if (account != null && !stoppedLoaded) {
                ScreenControlHealthEvaluation(PhoneControlGrantHealth.Inactive)
            } else {
                evaluateScreenControlHealth(
                    store = effectiveStore,
                    subjects = allSubjects,
                    activeTaskId = activeTaskId,
                    activeSessionId = activeSessionId,
                    primarySubject = primarySubject,
                    stoppedKeyCheck = { grant, guide ->
                        isScreenControlGrantStopped(stopAccountId, effectiveProfile, grant, guide)
                    },
                )
            }
        }
    val grantHealth = healthEvaluation.health
    val activeScopedHint =
        grantHealth == PhoneControlGrantHealth.LegacyRestricted &&
            healthEvaluation.activeGrant?.dataScope?.allowSystemUiControl == false &&
            healthEvaluation.activeGuide?.let { activeGuide ->
                healthEvaluation.activeGrant?.let { activeGrant ->
                    !isScreenControlGrantStopped(stopAccountId, effectiveProfile, activeGrant, activeGuide)
                }
            } == true

    LaunchedEffect(
        effectiveStore,
        effectiveCoordinator,
        primarySubject,
        allSubjects,
        stopAccountId,
        effectiveProfile,
        grantRevision,
        stoppedRevision,
        stoppedLoaded,
        resume,
        canControl,
        activeTaskId,
        activeSessionId,
    ) {
        if (account != null && !stoppedLoaded) return@LaunchedEffect
        val targetPrimary = primarySubject ?: return@LaunchedEffect
        if (!stillCurrent()) return@LaunchedEffect
        val targets = (allSubjects + targetPrimary).distinctBy { it.storageKey() }
        // Never reconcile without task context while a DURING_TASK screen grant is active.
        val hasActiveDuringTaskWithoutContext =
            activeTaskId == null &&
                activeSessionId == null &&
                targets.any { subject ->
                    effectiveStore
                        .activeGrantsFor(subject)
                        .any {
                            it.capability == MobileCapability.DEVICE_EXECUTION &&
                                it.duration == MobileGrantDuration.DURING_TASK
                        }
                }
        if (hasActiveDuringTaskWithoutContext) return@LaunchedEffect
        reconcileScreenControlGrants(
            store = effectiveStore,
            coordinator = effectiveCoordinator,
            primarySubject = targetPrimary,
            allSubjects = targets,
            activeTaskId = activeTaskId,
            activeSessionId = activeSessionId,
            pauseStore = PhoneAssistService.autonomousPauses,
            stoppedKeyCheck = { grant, guide ->
                isScreenControlGrantStopped(stopAccountId, effectiveProfile, grant, guide)
            },
            onPreserveStopped = { _, _, newGrant, newGuide ->
                markScreenControlGrantStopped(stopAccountId, effectiveProfile, newGrant, newGuide)
            },
        )
    }

    fun activatePhoneControl() {
        val targetAccount = account
        val targetProfile = effectiveProfile
        val targetPrimary = primarySubject ?: return
        val targets = liveDevices()
        if (targets.isEmpty()) return
        val source =
            if (targetAccount != null && targetProfile != null && targetAccount.api.hasSession()) {
                val display = profileLabel?.trim()?.takeIf(String::isNotEmpty) ?: targetProfile
                GuideSource(targetAccount, targetProfile, display)
            } else {
                null
            }
        enableUnifiedPhoneControl(
            store = effectiveStore,
            coordinator = effectiveCoordinator,
            primarySubject = targetPrimary,
            allSubjects = targets,
            onClearStopped = { saved, guide ->
                if (source != null) {
                    PhoneAssistService.clearStoppedAutonomousGrant(source, saved, guide)
                }
            },
            onSync = { saved, _ ->
                if (source != null) {
                    PhoneAssistService.syncAutonomousGuideGrant(
                        source = source,
                        store = effectiveStore,
                        subjects = targets,
                        primarySubject = targetPrimary,
                        activeTaskId = activeTaskId,
                        activeSessionId = activeSessionId,
                        expectedGrant = saved,
                    )
                }
            },
        )
        grantRevision++
        onPolicyChanged()
    }

    fun deactivatePhoneControl() {
        settingsReturn.clear()
        val targets = liveDevices()
        if (targets.isEmpty()) {
            PhoneAssistService.active?.finishSession()
            PhoneAssistService.clearAutonomousGuideGrant()
            grantRevision++
            onPolicyChanged()
            return
        }
        disableUnifiedPhoneControl(
            coordinator = effectiveCoordinator,
            allSubjects = targets,
            onClearAutonomous = { PhoneAssistService.clearAutonomousGuideGrant() },
            onFinishService = { PhoneAssistService.active?.finishSession() },
        )
        grantRevision++
        onPolicyChanged()
    }

    ObservePhoneControlReturn(settingsReturn, enabled = { PhoneAssist.isEnabled(context) }) {
        if (stillCurrent()) activatePhoneControl()
    }
    val returnedWithoutAccessibility = settingsReturn.returnedWithoutAccessibility
    val switchState =
        computePhoneControlSwitchState(
            grantActive = grantHealth == PhoneControlGrantHealth.FullActive,
            accessibilityEnabled = accessibilityEnabled,
            returnedWithoutAccessibility = returnedWithoutAccessibility,
            grantHealth = grantHealth,
            activeScopedHint = activeScopedHint,
            locale = LocalHermesLocale.current,
        )

    fun onToggle(nextChecked: Boolean) {
        if (!canControl || previewOnly) return
        if (!nextChecked) {
            deactivatePhoneControl()
            return
        }
        if (!stillCurrent()) return
        if (PhoneAssist.isEnabled(context)) {
            settingsReturn.clear()
            activatePhoneControl()
        } else {
            settingsReturn.begin(System.currentTimeMillis())
            if (!PhoneAssist.openSettings(context)) settingsReturn.clear()
        }
    }

    val containerModifier =
        when {
            shape != null -> modifier.fillMaxWidth().clip(shape).background(containerColor, shape)
            wrappedInCard -> modifier.fillMaxWidth().hermesSegmentedCard(index = index, count = count, containerColor = containerColor)
            else -> modifier.fillMaxWidth()
        }

    PhoneControlSwitchBody(
        switchState = switchState,
        bot = primarySubject?.botProfile ?: effectiveProfile,
        canControl = canControl,
        modifier = containerModifier,
        leadingIcon = leadingIcon,
        compact = !wrappedInCard && shape == null && leadingIcon == null,
        onToggle = ::onToggle,
    )
}

@Composable
internal fun PhoneControlSwitchBody(
    switchState: PhoneControlSwitchState,
    bot: String?,
    canControl: Boolean,
    modifier: Modifier = Modifier,
    leadingIcon: HermesIcon? = null,
    compact: Boolean = false,
    onToggle: (Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val owner = bot?.trim()?.takeIf { it.isNotEmpty() && canControl }
    val enabled = owner != null
    val checked = enabled && switchState.checked
    val limited = hermesString(AppStringKey.CONTROL_LIMITED_STATE)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .testTag("inline-phone-control-switch")
                .semantics {
                    if (enabled && switchState.grantHealth == PhoneControlGrantHealth.LegacyRestricted) {
                        stateDescription = limited
                    }
                }.toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onToggle,
                ).padding(
                    horizontal = if (compact) 2.dp else 16.dp,
                    vertical = 8.dp,
                ),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            Box(
                modifier = Modifier.size(28.dp),
                contentAlignment = Alignment.Center,
            ) {
                HermesIconGlyph(
                    icon = leadingIcon,
                    contentDescription = null,
                    size = 21.dp,
                    tint = if (enabled) scheme.primary else scheme.onSurfaceVariant,
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = hermesString(AppStringKey.CONTROL_TITLE),
                color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = if (enabled) switchState.subtitle else hermesString(AppStringKey.CONTROL_CHOOSE),
                modifier = Modifier.testTag("phone-control-status"),
                color = if (checked) scheme.primary else scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            if (owner != null) {
                Text(
                    text = hermesString(AppStringKey.CONTROL_SCOPE, "\u2068$owner\u2069"),
                    modifier = Modifier.testTag("phone-control-scope"),
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            modifier = Modifier.clearAndSetSemantics {},
            colors = hermesSwitchColors(LocalPalette.current),
        )
    }
}
