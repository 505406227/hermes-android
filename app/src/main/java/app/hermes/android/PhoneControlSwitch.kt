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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import java.util.UUID

internal data class PhoneControlSwitchState(
    val checked: Boolean,
    val subtitle: String,
    val grantActive: Boolean,
    val accessibilityEnabled: Boolean,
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
): PhoneControlSwitchState =
    when {
        grantActive && accessibilityEnabled ->
            PhoneControlSwitchState(
                checked = true,
                subtitle = "已开启 · 可帮你点击和滑动屏幕",
                grantActive = true,
                accessibilityEnabled = true,
            )
        !accessibilityEnabled && (grantActive || returnedWithoutAccessibility) ->
            PhoneControlSwitchState(
                checked = false,
                subtitle = "需要开启系统无障碍",
                grantActive = grantActive,
                accessibilityEnabled = false,
            )
        else ->
            PhoneControlSwitchState(
                checked = false,
                subtitle = "关闭 · 不会自动操作屏幕",
                grantActive = false,
                accessibilityEnabled = accessibilityEnabled,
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
        awaitingStartedAtWallMs > 0L &&
            nowWallMs > 0L &&
            nowWallMs - awaitingStartedAtWallMs > AWAITING_ACCESSIBILITY_TTL_MS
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
): Boolean = activeAutonomousGuideGrant(store, subjects, nowWallMs) != null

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
    onClearAutonomous()
    onFinishService()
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
    modifier: Modifier = Modifier,
    onPolicyChanged: () -> Unit = {},
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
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

    val accountIdentity = account?.storage?.identity.orEmpty()
    val saveKey = "$accountIdentity:${effectiveProfile.orEmpty()}"
    var awaitingAccessibility by rememberSaveable(saveKey) { mutableStateOf(false) }
    var awaitingAccessibilityAtMs by rememberSaveable(saveKey) { mutableStateOf(0L) }
    var returnedWithoutAccessibility by rememberSaveable(saveKey) { mutableStateOf(false) }

    val canUseAccount =
        account != null &&
            effectiveProfile != null &&
            account.api.hasSession()
    val canControl = canUseAccount || primarySubjectOverride != null

    val primarySubject =
        remember(context, account, effectiveProfile, regRevision, primarySubjectOverride) {
            primarySubjectOverride
                ?: if (account != null && effectiveProfile != null) {
                    resolveScreenControlGrantSubject(context, account.api, account, effectiveProfile)
                } else {
                    null
                }
        }
    val allSubjects =
        remember(context, account, effectiveProfile, regRevision, primarySubject, allSubjectsOverride) {
            buildList {
                if (allSubjectsOverride != null) addAll(allSubjectsOverride)
                if (account != null && effectiveProfile != null) {
                    addAll(resolveAllScreenControlGrantSubjects(context, account.api, account, effectiveProfile))
                }
                if (primarySubject != null) add(primarySubject)
            }.distinctBy { it.storageKey() }
        }

    DisposableEffect(effectiveStore) {
        val handle =
            effectiveStore.addListener {
                grantRevision++
            }
        onDispose { handle.close() }
    }

    val accessibilityEnabled =
        accessibilityEnabledOverride ?: remember(context, resume) { PhoneAssist.isEnabled(context) }
    val grantActive =
        remember(effectiveStore, allSubjects, grantRevision, resume) {
            hasActivePhoneControlGrant(effectiveStore, allSubjects)
        }

    fun activatePhoneControl() {
        val targetAccount = account
        val targetProfile = effectiveProfile
        val targetPrimary =
            primarySubject
                ?: if (targetAccount != null && targetProfile != null) {
                    resolveScreenControlGrantSubject(context, targetAccount.api, targetAccount, targetProfile)
                } else {
                    null
                }
                ?: return
        val targets =
            (allSubjects + targetPrimary).distinctBy { it.storageKey() }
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
            onSync = { saved, guide ->
                if (source != null) {
                    PhoneAssistService.syncAutonomousGuideGrant(
                        source = source,
                        grant = guide,
                        grantId = saved.grantId,
                        expiresAtWallMs = saved.expiresAtWallMs,
                        grantCreatedAtWallMs = saved.createdAtWallMs,
                    )
                }
            },
        )
        grantRevision++
        onPolicyChanged()
    }

    fun deactivatePhoneControl() {
        awaitingAccessibility = false
        awaitingAccessibilityAtMs = 0L
        returnedWithoutAccessibility = false
        val targets =
            buildList {
                addAll(allSubjects)
                if (account != null && effectiveProfile != null) {
                    addAll(resolveAllScreenControlGrantSubjects(context, account.api, account, effectiveProfile))
                }
            }.distinctBy { it.storageKey() }
        disableUnifiedPhoneControl(
            coordinator = effectiveCoordinator,
            allSubjects = targets,
            onClearAutonomous = { PhoneAssistService.clearAutonomousGuideGrant() },
            onFinishService = { PhoneAssistService.active?.finishSession() },
        )
        grantRevision++
        onPolicyChanged()
    }

    LaunchedEffect(resume) {
        if (resume == 0) return@LaunchedEffect
        val enabledOnResume = PhoneAssist.isEnabled(context)
        val action =
            resolvePhoneControlResume(
                awaitingAccessibility = awaitingAccessibility,
                accessibilityEnabled = enabledOnResume,
                awaitingStartedAtWallMs = awaitingAccessibilityAtMs,
                nowWallMs = System.currentTimeMillis(),
            )
        if (action.clearAwaiting) {
            awaitingAccessibility = false
            awaitingAccessibilityAtMs = 0L
            returnedWithoutAccessibility = action.returnedWithoutAccessibility
            if (action.autoEnableNow && canControl) {
                activatePhoneControl()
            }
        } else if (enabledOnResume && returnedWithoutAccessibility) {
            returnedWithoutAccessibility = false
        }
    }

    val switchState =
        computePhoneControlSwitchState(
            grantActive = grantActive,
            accessibilityEnabled = accessibilityEnabled,
            returnedWithoutAccessibility = returnedWithoutAccessibility,
        )

    fun onToggle(nextChecked: Boolean) {
        if (!canControl) return
        if (!nextChecked) {
            deactivatePhoneControl()
            return
        }
        val enabledNow = PhoneAssist.isEnabled(context)
        if (enabledNow) {
            returnedWithoutAccessibility = false
            awaitingAccessibility = false
            awaitingAccessibilityAtMs = 0L
            activatePhoneControl()
        } else {
            awaitingAccessibility = true
            awaitingAccessibilityAtMs = System.currentTimeMillis()
            returnedWithoutAccessibility = false
            PhoneAssist.openSettings(context)
        }
    }

    val containerModifier =
        when {
            shape != null -> modifier.fillMaxWidth().clip(shape).background(containerColor, shape)
            wrappedInCard -> modifier.fillMaxWidth().hermesSegmentedCard(index = index, count = count, containerColor = containerColor)
            else -> modifier.fillMaxWidth()
        }

    Row(
        modifier =
            containerModifier
                .heightIn(min = 56.dp)
                .testTag("inline-phone-control-switch")
                .toggleable(
                    value = switchState.checked,
                    enabled = canControl,
                    role = Role.Switch,
                    onValueChange = ::onToggle,
                ).padding(
                    horizontal = if (wrappedInCard || shape != null || leadingIcon != null) 16.dp else 2.dp,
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
                    tint = if (canControl) scheme.primary else scheme.onSurfaceVariant,
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "允许操控手机",
                color = if (canControl) scheme.onSurface else scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (switchState.subtitle.isNotEmpty()) {
                Text(
                    text = switchState.subtitle,
                    color =
                        if (switchState.checked) {
                            scheme.primary
                        } else {
                            scheme.onSurfaceVariant
                        },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Switch(
            checked = switchState.checked,
            onCheckedChange = ::onToggle,
            enabled = canControl,
            modifier = Modifier.clearAndSetSemantics {},
            colors = hermesSwitchColors(LocalPalette.current),
        )
    }
}
