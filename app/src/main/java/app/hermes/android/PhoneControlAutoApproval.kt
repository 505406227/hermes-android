package app.hermes.android

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal val AUTO_APPROVABLE_PHONE_CUA_ACTIONS =
    setOf(
        "click",
        "double_click",
        "triple_click",
        "right_click",
        "middle_click",
        "drag",
        "scroll",
        "type",
        "key",
        "set_value",
        "focus_app",
        "bring_to_front",
        "move",
    )

internal val PHONE_CUA_TEXT_INPUT_ACTIONS = setOf("type", "set_value", "key")

private val phoneCuaDescriptionRegex = Regex("""^Allow computer_use to perform `([a-z_]+)`\?$""")

/**
 * Pure decision gate for zero-touch `"once"` auto-approval of strictly in-scope local
 * `computer_use(device="user")` actions. Fails closed to manual approval on any ambiguity,
 * remote-desktop call, expanded privilege field, missing grant, paused state, or mismatch.
 */
internal fun evaluatePhoneControlAutoApproval(
    approval: Part.Approval,
    turnParts: List<Part>,
    activeGuideAccountIdentity: String?,
    activeGuideProfile: String?,
    turnAccountIdentity: String?,
    turnProfile: String?,
    guideActiveAndUnpaused: Boolean,
    guideGrant: GuideGrant?,
    mobileGrantAutoInScope: Boolean,
    phoneUnlocked: Boolean,
    selfAppProtectedScreenActive: Boolean,
    nowWallMs: Long = System.currentTimeMillis(),
): Boolean {
    if (approval.resolved != null || approval.promptExpired(nowWallMs) || "once" !in approval.choices) {
        return false
    }
    val unmodifiedCuaPrompt =
        approval.edit == null &&
            !approval.editUnavailable &&
            approval.kind == null &&
            approval.path == null &&
            approval.host == null &&
            approval.effect == null &&
            approval.jobs.isEmpty() &&
            !approval.jobsUnavailable &&
            approval.runsOn == null &&
            approval.boundary == null &&
            (approval.toolName == null || approval.toolName == "computer_use")
    if (!unmodifiedCuaPrompt) return false
    if (!approval.command.startsWith("computer_use: ")) return false
    val action = phoneCuaDescriptionRegex.matchEntire(approval.description)?.groupValues?.get(1) ?: return false
    if (action !in AUTO_APPROVABLE_PHONE_CUA_ACTIONS) return false

    val openCuaTools =
        turnParts.filterIsInstance<Part.Tool>().filter {
            it.status == "started" && it.name == "computer_use"
        }
    if (openCuaTools.isEmpty() || openCuaTools.any { it.device != ToolDevice.User }) {
        return false
    }

    if (!guideActiveAndUnpaused ||
        !phoneUnlocked ||
        selfAppProtectedScreenActive ||
        !mobileGrantAutoInScope ||
        turnProfile.isNullOrBlank() ||
        activeGuideProfile != turnProfile ||
        turnAccountIdentity.isNullOrBlank() ||
        activeGuideAccountIdentity != turnAccountIdentity ||
        guideGrant == null ||
        (!guideGrant.controlAll && guideGrant.controls.isEmpty())
    ) {
        return false
    }
    if (action in PHONE_CUA_TEXT_INPUT_ACTIONS && !guideGrant.fill) {
        return false
    }
    return true
}

/**
 * Verifies that [store] holds an active, non-expired `DEVICE_EXECUTION` grant for one of
 * [subjects] permitting [MobileOperationType.EXECUTE] with [MobileConfirmationMode.AUTO_IN_SCOPE]
 * (and no newer/equal-timestamp active `DENY` rule overriding it).
 * Never treats `ALWAYS_ASK` or `EXECUTE` overrides set to `ALWAYS_ASK` as auto-approvable.
 */
internal fun hasActiveAutoInScopePhoneControlGrant(
    store: MobileGrantStore,
    subjects: List<MobileGrantSubject>,
    nowWallMs: Long = System.currentTimeMillis(),
    activeTaskId: String? = null,
    activeSessionId: String? = null,
): Boolean {
    if (subjects.isEmpty()) return false
    val distinctSubjects = subjects.distinctBy { it.storageKey() }
    // Fail closed if any candidate subject record is corrupted/unreadable so a hidden DENY cannot be bypassed.
    if (distinctSubjects.any { store.isUnreadable(it) }) return false
    val allActive =
        distinctSubjects.flatMap { subject ->
            store
                .activeGrantsFor(subject, nowWallMs)
                .filter { it.capability == MobileCapability.DEVICE_EXECUTION }
        }
    val activeDenies = allActive.filter { it.duration == MobileGrantDuration.DENY }
    val deniedSubjectKeys = activeDenies.mapTo(hashSetOf()) { it.subject.storageKey() }
    val newestDenyWallMs = activeDenies.maxOfOrNull { it.createdAtWallMs }
    val eligiblePermitting =
        allActive
            .filter { grant ->
                grant.duration != MobileGrantDuration.DENY &&
                    grant.duration != MobileGrantDuration.ONCE &&
                    grant.isPermittingAt(nowWallMs) &&
                    grant.subject.storageKey() !in deniedSubjectKeys &&
                    (grant.duration != MobileGrantDuration.DURING_TASK || grant.matchesTask(activeTaskId, activeSessionId))
            }.sortedWith(
                compareByDescending<MobileCapabilityGrant> { it.createdAtWallMs }
                    .thenByDescending { it.grantId },
            )
    val winner = eligiblePermitting.firstOrNull() ?: return false
    if (newestDenyWallMs != null && newestDenyWallMs >= winner.createdAtWallMs) return false
    return MobileOperationType.EXECUTE in winner.allowedOperations &&
        winner.confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE &&
        winner.effectiveConfirmationMode(MobileOperationType.EXECUTE) == MobileConfirmationMode.AUTO_IN_SCOPE
}

/**
 * Pure-JVM ref-counted guard tracking visible in-app blocking prompts (morphed Approval/Clarify)
 * so taps inside Hermes Android to answer the prompt do not trigger `TouchYield`.
 */
internal class InAppPromptGuard {
    private val depth = AtomicInteger(0)

    val currentDepth: Int
        get() = depth.get().coerceAtLeast(0)

    val isActive: Boolean
        get() = depth.get() > 0

    fun enter(
        onEntered: () -> Unit = {},
        onExited: () -> Unit = {},
    ): AutoCloseable {
        if (depth.incrementAndGet() == 1) {
            onEntered()
        }
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                val remaining = depth.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
                if (remaining == 0) {
                    onExited()
                }
            }
        }
    }

    fun resetForTest() {
        depth.set(0)
    }
}
