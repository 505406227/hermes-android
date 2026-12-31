package app.hermes.android

internal fun guidePausePrefix(accountIdentity: String?): String =
    if (accountIdentity == null) "paused:" else "paused:${phoneTextDigest(accountIdentity)}:"

internal fun MobileCapabilityGrant.guidePauseKey(): String =
    guidePausePrefix(subject.accountIdentity) +
        phoneTextDigest("${subject.storageKey()}\u0000$grantId\u0000$createdAtWallMs\u0000$revocationGeneration")

/** Re-resolve the same selection, including sibling deny and task scope, before using a cached guide. */
internal class AutonomousGuideAuthorization(
    private val store: MobileGrantStore,
    private val subjects: List<MobileGrantSubject>,
    private val primarySubject: MobileGrantSubject?,
    private val activeTaskId: String?,
    private val activeSessionId: String?,
    private val expected: MobileCapabilityGrant,
) {
    fun current(
        account: String,
        profile: String,
        nowWallMs: Long = System.currentTimeMillis(),
    ): Boolean =
        expected.subject.accountIdentity == account &&
            expected.subject.botProfile == profile &&
            runCatching {
                activeAutonomousGuideGrant(
                    store,
                    subjects,
                    nowWallMs,
                    activeTaskId,
                    activeSessionId,
                    primarySubject,
                )?.first == expected
            }.getOrDefault(false)

    fun observe(onChanged: () -> Unit): AutoCloseable =
        store.addListener { subject ->
            if (subject == null || subjects.any { it.matches(subject) }) onChanged()
        }

    /** Switching bots, a temporary deny or an unreadable store do not retire a pause. */
    fun forgetIfRetired(
        pauses: GuidePauseStore,
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        val current = runCatching { store.grantById(expected.subject, expected.grantId) }.getOrNull()
        if (expected.isExpired(nowWallMs) ||
            current != null &&
            (current.isRevoked || current.revocationGeneration != expected.revocationGeneration)
        ) {
            pauses.forget(expected.guidePauseKey())
        }
    }
}

/**
 * Runtime screen-control grant consumed by [PhoneAssistService] and [ScreenGuideSession].
 * May originate from either a foreground [GuideSetup] choice or a persisted autonomous
 * [MobileCapability.DEVICE_EXECUTION] grant via [fromMobileGrant].
 */
internal data class GuideGrant(
    val readAll: Boolean = false,
    val apps: Set<String> = emptySet(),
    val controlAll: Boolean = false,
    val controls: Set<String> = emptySet(),
    val fill: Boolean = false,
    val allowSelfApp: Boolean = false,
    val allowSystemUi: Boolean = false,
    val allowSelfAppControl: Boolean = allowSelfApp && controlAll,
    val allowSystemUiControl: Boolean = allowSystemUi && controlAll,
    val readOnlyPackages: Set<String> = emptySet(),
    val autonomousPauseKey: String? = null,
) {
    val valid: Boolean
        get() {
            val hardBlocked = phoneAssistHardSecurityPackages()
            return (readAll || apps.isNotEmpty() || allowSelfApp || allowSystemUi) &&
                apps.none { it.isBlank() || it in hardBlocked } &&
                controls.none { it.isBlank() || it in hardBlocked } &&
                (readAll || (!controlAll && apps.containsAll(controls))) &&
                (!allowSelfAppControl || allowSelfApp) &&
                (!allowSystemUiControl || allowSystemUi) &&
                (!fill || controlAll || controls.isNotEmpty() || allowSelfAppControl || allowSystemUiControl)
        }

    fun canRead(pkg: String): Boolean =
        pkg.isNotBlank() &&
            pkg !in phoneAssistHardSecurityPackages() &&
            (readAll || pkg in apps)

    fun canControl(pkg: String): Boolean = canRead(pkg) && pkg !in readOnlyPackages && ((readAll && controlAll) || pkg in controls)

    /**
     * Expands [allowSelfApp] and [allowSystemUi] against concrete device package names so
     * single-argument [canRead]/[canControl]/[allowsStep] checks honor self-app and system-UI
     * permissions (and strictly block control when [allowSelfAppControl]/[allowSystemUiControl]
     * is false even if [readAll] and [controlAll] are true).
     */
    fun resolveForDevice(
        selfPackage: String,
        systemUiPackages: Set<String> = emptySet(),
    ): GuideGrant {
        val hardBlocked = phoneAssistHardSecurityPackages()
        val extraRead =
            buildSet {
                if (allowSelfApp && selfPackage.isNotBlank() && selfPackage !in hardBlocked) {
                    add(selfPackage)
                }
                if (allowSystemUi) {
                    systemUiPackages.filter { it.isNotBlank() && it !in hardBlocked }.forEach(::add)
                }
            }
        val extraControl =
            buildSet {
                if (allowSelfApp && allowSelfAppControl && selfPackage.isNotBlank() && selfPackage !in hardBlocked) {
                    add(selfPackage)
                }
                if (allowSystemUi && allowSystemUiControl) {
                    systemUiPackages.filter { it.isNotBlank() && it !in hardBlocked }.forEach(::add)
                }
            }
        val restrictedReadOnly =
            buildSet {
                addAll(readOnlyPackages)
                if (selfPackage.isNotBlank() && (!allowSelfApp || !allowSelfAppControl)) {
                    add(selfPackage)
                }
                if (!allowSystemUi || !allowSystemUiControl) {
                    systemUiPackages.filter(String::isNotBlank).forEach(::add)
                }
            }
        val mergedApps = if (readAll) apps - hardBlocked else (apps + extraRead) - hardBlocked
        val mergedControls =
            if (readAll && controlAll) {
                (controls - hardBlocked) - restrictedReadOnly
            } else {
                ((controls + extraControl) - hardBlocked) - restrictedReadOnly
            }
        return copy(
            apps = mergedApps,
            controls = mergedControls,
            readOnlyPackages = restrictedReadOnly,
        )
    }

    override fun toString() = "GuideGrant(redacted)"

    companion object {
        fun fromMobileGrant(
            grant: MobileCapabilityGrant,
            selfPackageName: String? = null,
            systemUiPackages: Set<String> = emptySet(),
            nowWallMs: Long = System.currentTimeMillis(),
        ): GuideGrant? {
            if (grant.capability != MobileCapability.DEVICE_EXECUTION) return null
            if (grant.duration == MobileGrantDuration.ONCE) return null
            if (!grant.isPermittingAt(nowWallMs)) return null
            val allowRead =
                MobileOperationType.READ in grant.allowedOperations &&
                    grant.effectiveConfirmationMode(MobileOperationType.READ) == MobileConfirmationMode.AUTO_IN_SCOPE
            if (!allowRead) return null
            val allowExecute =
                MobileOperationType.EXECUTE in grant.allowedOperations &&
                    grant.effectiveConfirmationMode(MobileOperationType.EXECUTE) == MobileConfirmationMode.AUTO_IN_SCOPE

            val hardBlocked = phoneAssistHardSecurityPackages()
            val scope = grant.dataScope
            val cleanedApps =
                scope.screenAllowedApps
                    .map(String::trim)
                    .filter { it.isNotBlank() && it !in hardBlocked }
                    .toSet()
            val readAll = scope.screenReadAll
            val controlAll = allowExecute && readAll && scope.screenControlAll
            val readApps = if (readAll) emptySet() else cleanedApps
            val controlApps =
                when {
                    !allowExecute -> emptySet()
                    controlAll -> emptySet()
                    else -> cleanedApps
                }
            val allowSelfApp = scope.allowSelfAppControl
            val allowSystemUi = scope.allowSystemUiControl
            val allowSelfAppControl = allowExecute && allowSelfApp
            val allowSystemUiControl = allowExecute && allowSystemUi
            val canControlAnything =
                controlAll || controlApps.isNotEmpty() || allowSelfAppControl || allowSystemUiControl
            val base =
                GuideGrant(
                    readAll = readAll,
                    apps = readApps,
                    controlAll = controlAll,
                    controls = controlApps,
                    fill = canControlAnything && scope.screenAllowTextInput,
                    allowSelfApp = allowSelfApp,
                    allowSystemUi = allowSystemUi,
                    allowSelfAppControl = allowSelfAppControl,
                    allowSystemUiControl = allowSystemUiControl,
                    autonomousPauseKey = grant.guidePauseKey(),
                )
            val resolved =
                if (!selfPackageName.isNullOrBlank() || systemUiPackages.isNotEmpty()) {
                    base.resolveForDevice(selfPackageName.orEmpty(), systemUiPackages)
                } else {
                    base
                }
            return resolved.takeIf { it.valid }
        }
    }
}

internal fun activeAutonomousGuideGrant(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    nowWallMs: Long = System.currentTimeMillis(),
    activeTaskId: String? = null,
    activeSessionId: String? = null,
    primarySubject: MobileGrantSubject? = null,
): Pair<MobileCapabilityGrant, GuideGrant>? =
    activeAutonomousGuideGrant(
        store = store,
        subjects = listOf(subject),
        nowWallMs = nowWallMs,
        activeTaskId = activeTaskId,
        activeSessionId = activeSessionId,
        primarySubject = primarySubject,
    )

internal fun activeAutonomousGuideGrant(
    store: MobileGrantStore,
    subjects: List<MobileGrantSubject>,
    nowWallMs: Long = System.currentTimeMillis(),
    activeTaskId: String? = null,
    activeSessionId: String? = null,
    primarySubject: MobileGrantSubject? = null,
): Pair<MobileCapabilityGrant, GuideGrant>? {
    if (subjects.isEmpty()) return null
    if (primarySubject != null && store.isRetired(primarySubject)) return null
    val distinctSubjects = subjects.distinctBy { it.storageKey() }
    val allActive =
        distinctSubjects.flatMap { subject ->
            store
                .activeGrantsFor(subject, nowWallMs)
                .filter { it.capability == MobileCapability.DEVICE_EXECUTION }
        }
    val activeDenies = allActive.filter { it.duration == MobileGrantDuration.DENY }
    val deniedSubjectKeys = activeDenies.mapTo(hashSetOf()) { it.subject.storageKey() }
    val candidates =
        allActive
            .mapNotNull { grant ->
                if (grant.duration == MobileGrantDuration.DENY || grant.duration == MobileGrantDuration.ONCE) {
                    return@mapNotNull null
                }
                if (grant.subject.storageKey() in deniedSubjectKeys) {
                    return@mapNotNull null
                }
                if (grant.duration == MobileGrantDuration.DURING_TASK &&
                    !grant.matchesTask(activeTaskId, activeSessionId)
                ) {
                    return@mapNotNull null
                }
                val mapped = GuideGrant.fromMobileGrant(grant, nowWallMs = nowWallMs) ?: return@mapNotNull null
                grant to mapped
            }.sortedWith(
                compareByDescending<Pair<MobileCapabilityGrant, GuideGrant>> { it.first.createdAtWallMs }
                    .thenBy { if (primarySubject != null && it.first.subject.matches(primarySubject)) 0 else 1 }
                    .thenByDescending { it.first.grantId },
            )
    val best = candidates.firstOrNull() ?: return null
    // Same-subject DENY is already excluded above; cross-subject DENY blocks equal or newer timestamps.
    if (activeDenies.any { it.createdAtWallMs >= best.first.createdAtWallMs }) return null
    return best
}
