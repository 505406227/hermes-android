package app.hermes.android

import java.util.UUID

internal enum class PhoneControlGrantHealth {
    FullActive,
    LegacyRestricted,
    StoppedByUser,
    Inactive,
}

internal data class ScreenControlHealthEvaluation(
    val health: PhoneControlGrantHealth,
    val activeGrant: MobileCapabilityGrant? = null,
    val activeGuide: GuideGrant? = null,
)

internal data class ScreenControlReconcileResult(
    val health: PhoneControlGrantHealth,
    val activeGrant: MobileCapabilityGrant?,
    val activeGuide: GuideGrant?,
    val tightenedLegacySystemUi: Boolean,
    val removedStaleDenies: Int,
    val revokedDuplicates: Int,
)

/**
 * Selects the runtime grant synced into `PhoneAssistService`.
 * Unified full-control UI switches still treat only [PhoneControlGrantHealth.FullActive] as ON,
 * while valid `DURING_TASK`, `TIMED_CUSTOM`, and scoped/read-only `DEVICE_EXECUTION` grants remain
 * executable within their own boundaries unless stopped by the user or holding legacy
 * `allowSystemUiControl = true`.
 */
internal fun resolveAutonomousSyncedGrant(
    reconciled: ScreenControlReconcileResult?,
    stoppedKeyCheck: (MobileCapabilityGrant, GuideGrant) -> Boolean,
): Pair<MobileCapabilityGrant, GuideGrant>? {
    if (reconciled == null) return null
    val grant = reconciled.activeGrant ?: return null
    val guide = reconciled.activeGuide ?: return null
    return when (reconciled.health) {
        PhoneControlGrantHealth.FullActive -> grant to guide
        PhoneControlGrantHealth.LegacyRestricted -> {
            if (!grant.dataScope.allowSystemUiControl && !stoppedKeyCheck(grant, guide)) {
                grant to guide
            } else {
                null
            }
        }
        PhoneControlGrantHealth.StoppedByUser,
        PhoneControlGrantHealth.Inactive,
        -> null
    }
}

internal fun isScreenControlGrantStopped(
    accountIdentity: String?,
    profile: String?,
    grant: MobileCapabilityGrant,
    guide: GuideGrant,
): Boolean {
    if (accountIdentity.isNullOrBlank() || profile.isNullOrBlank()) return false
    return PhoneAssistService.isAutonomousStopKeyRecorded(
        autonomousGuideStopKey(
            accountIdentity = accountIdentity,
            profile = profile,
            grant = guide,
            grantId = grant.grantId,
            expiresAtWallMs = grant.expiresAtWallMs,
            grantCreatedAtWallMs = grant.createdAtWallMs,
        ),
    )
}

internal fun markScreenControlGrantStopped(
    accountIdentity: String?,
    profile: String?,
    grant: MobileCapabilityGrant,
    guide: GuideGrant,
): Boolean {
    if (accountIdentity.isNullOrBlank() || profile.isNullOrBlank()) return false
    return PhoneAssistService.markAutonomousStopKey(
        autonomousGuideStopKey(
            accountIdentity = accountIdentity,
            profile = profile,
            grant = guide,
            grantId = grant.grantId,
            expiresAtWallMs = grant.expiresAtWallMs,
            grantCreatedAtWallMs = grant.createdAtWallMs,
        ),
    )
}

private fun hasFullUnifiedBase(
    grant: MobileCapabilityGrant,
    nowWallMs: Long,
): Boolean =
    grant.capability == MobileCapability.DEVICE_EXECUTION &&
        grant.isPermittingAt(nowWallMs) &&
        grant.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED &&
        MobileOperationType.READ in grant.allowedOperations &&
        MobileOperationType.EXECUTE in grant.allowedOperations &&
        grant.effectiveConfirmationMode(MobileOperationType.READ) == MobileConfirmationMode.AUTO_IN_SCOPE &&
        grant.effectiveConfirmationMode(MobileOperationType.EXECUTE) == MobileConfirmationMode.AUTO_IN_SCOPE &&
        grant.dataScope.screenReadAll &&
        grant.dataScope.screenControlAll &&
        grant.dataScope.allowSelfAppControl &&
        grant.dataScope.screenAllowTextInput &&
        !grant.allowBackground &&
        !grant.allowScreenLocked

internal fun isFullUnifiedPhoneControlGrant(
    grant: MobileCapabilityGrant,
    nowWallMs: Long = System.currentTimeMillis(),
): Boolean = hasFullUnifiedBase(grant, nowWallMs) && !grant.dataScope.allowSystemUiControl

private fun isFullScopeExceptSystemUi(
    grant: MobileCapabilityGrant,
    nowWallMs: Long,
): Boolean = hasFullUnifiedBase(grant, nowWallMs) && grant.dataScope.allowSystemUiControl

private class ScreenControlArbitration(
    val activeDenies: List<MobileCapabilityGrant>,
    val permittingGrants: List<Pair<MobileCapabilityGrant, GuideGrant>>,
    val winningDeny: MobileCapabilityGrant?,
    val winningPermitting: Pair<MobileCapabilityGrant, GuideGrant>?,
)

private fun arbitrateScreenControlGrants(
    store: MobileGrantStore,
    subjects: List<MobileGrantSubject>,
    primarySubject: MobileGrantSubject?,
    nowWallMs: Long,
    activeTaskId: String?,
    activeSessionId: String?,
): ScreenControlArbitration {
    val distinctSubjects = subjects.distinctBy { it.storageKey() }
    val allActive =
        distinctSubjects.flatMap { subject ->
            store
                .activeGrantsFor(subject, nowWallMs)
                .filter { it.capability == MobileCapability.DEVICE_EXECUTION }
        }
    return arbitrateActiveScreenGrants(allActive, primarySubject, nowWallMs, activeTaskId, activeSessionId)
}

private fun arbitrateActiveScreenGrants(
    allActive: List<MobileCapabilityGrant>,
    primarySubject: MobileGrantSubject?,
    nowWallMs: Long,
    activeTaskId: String?,
    activeSessionId: String?,
): ScreenControlArbitration {
    val activeDenies =
        allActive
            .filter { it.duration == MobileGrantDuration.DENY }
            .sortedWith(
                compareByDescending<MobileCapabilityGrant> { it.createdAtWallMs }
                    .thenBy { if (primarySubject != null && it.subject.matches(primarySubject)) 0 else 1 }
                    .thenByDescending { it.grantId },
            )
    val deniedSubjectKeys = activeDenies.mapTo(hashSetOf()) { it.subject.storageKey() }
    val permittingGrants =
        allActive.mapNotNull { grant ->
            if (grant.duration == MobileGrantDuration.DENY || grant.duration == MobileGrantDuration.ONCE) {
                return@mapNotNull null
            }
            if (grant.duration == MobileGrantDuration.DURING_TASK &&
                !grant.matchesTask(activeTaskId, activeSessionId)
            ) {
                return@mapNotNull null
            }
            val guide = GuideGrant.fromMobileGrant(grant, nowWallMs = nowWallMs) ?: return@mapNotNull null
            grant to guide
        }
    val eligiblePermitting =
        permittingGrants
            .filter { (grant, _) -> grant.subject.storageKey() !in deniedSubjectKeys }
            .sortedWith(
                compareByDescending<Pair<MobileCapabilityGrant, GuideGrant>> { it.first.createdAtWallMs }
                    .thenBy { if (primarySubject != null && it.first.subject.matches(primarySubject)) 0 else 1 }
                    .thenBy { if (isFullUnifiedPhoneControlGrant(it.first, nowWallMs)) 0 else 1 }
                    .thenByDescending { it.first.grantId },
            )
    val newestDeny = activeDenies.firstOrNull()
    val newestPermitting = eligiblePermitting.firstOrNull()
    return when {
        newestPermitting == null ->
            ScreenControlArbitration(
                activeDenies = activeDenies,
                permittingGrants = permittingGrants,
                winningDeny = newestDeny,
                winningPermitting = null,
            )
        // Same-millisecond ties conservatively prefer DENY over permitting grants.
        newestDeny != null && newestDeny.createdAtWallMs >= newestPermitting.first.createdAtWallMs ->
            ScreenControlArbitration(
                activeDenies = activeDenies,
                permittingGrants = permittingGrants,
                winningDeny = newestDeny,
                winningPermitting = null,
            )
        else ->
            ScreenControlArbitration(
                activeDenies = activeDenies,
                permittingGrants = permittingGrants,
                winningDeny = null,
                winningPermitting = newestPermitting,
            )
    }
}

/**
 * Pure read-only health check safe to call during Compose composition (zero storage writes).
 * Mutations and idempotent migrations run exclusively in [reconcileScreenControlGrants] or
 * [enableUnifiedPhoneControl].
 */
internal fun evaluateScreenControlHealth(
    store: MobileGrantStore,
    subjects: List<MobileGrantSubject>,
    nowWallMs: Long = System.currentTimeMillis(),
    activeTaskId: String? = null,
    activeSessionId: String? = null,
    primarySubject: MobileGrantSubject? = null,
    stoppedKeyCheck: (MobileCapabilityGrant, GuideGrant) -> Boolean = { _, _ -> false },
): ScreenControlHealthEvaluation {
    if (subjects.isEmpty()) return ScreenControlHealthEvaluation(PhoneControlGrantHealth.Inactive)
    if (primarySubject != null && store.isRetired(primarySubject)) {
        return ScreenControlHealthEvaluation(PhoneControlGrantHealth.Inactive)
    }
    val arbitration =
        arbitrateScreenControlGrants(
            store = store,
            subjects = subjects,
            primarySubject = primarySubject,
            nowWallMs = nowWallMs,
            activeTaskId = activeTaskId,
            activeSessionId = activeSessionId,
        )
    val (winner, winnerGuide) =
        arbitration.winningPermitting
            ?: return ScreenControlHealthEvaluation(PhoneControlGrantHealth.Inactive)
    return if (isFullUnifiedPhoneControlGrant(winner, nowWallMs)) {
        val health =
            if (stoppedKeyCheck(winner, winnerGuide)) {
                PhoneControlGrantHealth.StoppedByUser
            } else {
                PhoneControlGrantHealth.FullActive
            }
        ScreenControlHealthEvaluation(health = health, activeGrant = winner, activeGuide = winnerGuide)
    } else {
        ScreenControlHealthEvaluation(
            health = PhoneControlGrantHealth.LegacyRestricted,
            activeGrant = winner,
            activeGuide = winnerGuide,
        )
    }
}

/**
 * Idempotently reconciles persisted `DEVICE_EXECUTION` grants across [allSubjects] and
 * [primarySubject]:
 * - Never auto-enables when inactive or when the newest rule (or same-ms tie) is `DENY`.
 * - Never silently widens narrow/restricted legacy grants (`LegacyRestricted`).
 * - Safely tightens only full-scope legacy grants carrying `allowSystemUiControl = true`
 *   (revoke old grant first, preserve stopped status, then upsert narrowed replacement).
 * - Cleans stale sibling `DENY`s strictly older than the winning permitting grant and
 *   deduplicates multi-subject permitting grants onto [primarySubject] when full-scope.
 */
internal fun reconcileScreenControlGrants(
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator,
    primarySubject: MobileGrantSubject,
    allSubjects: List<MobileGrantSubject>,
    nowWallMs: Long = System.currentTimeMillis(),
    activeTaskId: String? = null,
    activeSessionId: String? = null,
    grantIdProvider: () -> String = { UUID.randomUUID().toString() },
    stoppedKeyCheck: (MobileCapabilityGrant, GuideGrant) -> Boolean = { _, _ -> false },
    pauseStore: GuidePauseStore? = null,
    onPreserveStopped: (
        oldGrant: MobileCapabilityGrant,
        oldGuide: GuideGrant,
        newGrant: MobileCapabilityGrant,
        newGuide: GuideGrant,
    ) -> Boolean = { _, _, _, _ -> false },
): ScreenControlReconcileResult {
    val distinctSubjects = (allSubjects + primarySubject).distinctBy { it.storageKey() }
    if (store.isRetired(primarySubject)) {
        return ScreenControlReconcileResult(
            health = PhoneControlGrantHealth.Inactive,
            activeGrant = null,
            activeGuide = null,
            tightenedLegacySystemUi = false,
            removedStaleDenies = 0,
            revokedDuplicates = 0,
        )
    }
    val arbitration =
        arbitrateScreenControlGrants(
            store = store,
            subjects = distinctSubjects,
            primarySubject = primarySubject,
            nowWallMs = nowWallMs,
            activeTaskId = activeTaskId,
            activeSessionId = activeSessionId,
        )

    val expected = mutableMapOf<String, GrantTransferGeneration>()

    fun revokeOriginal(grant: MobileCapabilityGrant): Boolean =
        try {
            coordinator.revokeGrant(grant.subject, grant.grantId, nowWallMs, expected = grant)
            val key = grant.subject.storageKey()
            expected[key]?.let { expected[key] = it.copy(capability = it.capability + 1L) }
            true
        } catch (_: GrantTransferChanged) {
            false
        }

    fun unavailable(
        removedDenies: Int,
        revoked: Int,
    ) = ScreenControlReconcileResult(PhoneControlGrantHealth.Inactive, null, null, false, removedDenies, revoked)

    val winningDeny = arbitration.winningDeny
    if (arbitration.winningPermitting == null) {
        var revoked = 0
        if (winningDeny != null) {
            for ((grant, _) in arbitration.permittingGrants) {
                if (grant.createdAtWallMs <= winningDeny.createdAtWallMs) {
                    if (!revokeOriginal(grant)) return unavailable(0, revoked)
                    revoked++
                }
            }
        }
        return ScreenControlReconcileResult(
            health = PhoneControlGrantHealth.Inactive,
            activeGrant = null,
            activeGuide = null,
            tightenedLegacySystemUi = false,
            removedStaleDenies = 0,
            revokedDuplicates = revoked,
        )
    }

    val (winner, winnerGuide) = arbitration.winningPermitting
    val isFull = isFullUnifiedPhoneControlGrant(winner, nowWallMs)
    val isV49SystemUiOnly = isFullScopeExceptSystemUi(winner, nowWallMs)
    if (isV49SystemUiOnly || isFull && !winner.subject.matches(primarySubject)) {
        for (device in listOf(winner.subject, primarySubject).distinctBy { it.storageKey() }) {
            expected[device.storageKey()] = store.transferGeneration(device, winner.capability) ?: return unavailable(0, 0)
        }
    }

    // Guard the normalized target generation before it becomes visible to synchronous grant listeners.
    fun saveReplacement(target: MobileCapabilityGrant): MobileCapabilityGrant? =
        try {
            coordinator
                .updateGrant(
                    target,
                    nowWallMs,
                    transfer =
                        GrantTransfer(winner.subject, expected) { current, saved ->
                            val active = current.filter { it.capability == MobileCapability.DEVICE_EXECUTION && it.isActiveAt(nowWallMs) }
                            val live = arbitrateActiveScreenGrants(active, primarySubject, nowWallMs, activeTaskId, activeSessionId)
                            // Legacy tightening already revoked its own winner. Pairing must still see the exact winner.
                            val sameSelection =
                                if (isV49SystemUiOnly) {
                                    live.winningDeny == null && live.winningPermitting == null
                                } else {
                                    live.winningPermitting?.first == winner && live.activeDenies.none { it.subject.matches(primarySubject) }
                                }
                            sameSelection && pauseStore?.preserve(winner, saved) != false
                        },
                ).first
        } catch (_: GrantTransferChanged) {
            null
        }

    if (isV49SystemUiOnly) {
        if (store.isRetired(primarySubject)) {
            return ScreenControlReconcileResult(
                health = PhoneControlGrantHealth.Inactive,
                activeGrant = null,
                activeGuide = null,
                tightenedLegacySystemUi = false,
                removedStaleDenies = 0,
                revokedDuplicates = 0,
            )
        }
        val wasStopped = stoppedKeyCheck(winner, winnerGuide)
        val tightened =
            winner.copy(
                grantId = grantIdProvider(),
                subject = primarySubject,
                dataScope = winner.dataScope.copy(allowSystemUiControl = false),
                revokedAtWallMs = null,
                consumedAtWallMs = null,
                revocationGeneration = 0L,
            )
        val tightenedGuide = requireNotNull(GuideGrant.fromMobileGrant(tightened, nowWallMs = nowWallMs))
        check(isFullUnifiedPhoneControlGrant(tightened, nowWallMs))
        // Record the replacement stop key before revoking/upserting so synchronous listeners never miss it.
        if (wasStopped && !onPreserveStopped(winner, winnerGuide, tightened, tightenedGuide)) {
            return unavailable(0, 0)
        }
        var removedStaleDenies = 0
        for (deny in arbitration.activeDenies) {
            if (!revokeOriginal(deny)) return unavailable(removedStaleDenies, 0)
            removedStaleDenies++
        }
        // Always revoke the old allowSystemUiControl=true grant before inserting the tightened replacement.
        if (!revokeOriginal(winner)) return unavailable(removedStaleDenies, 0)
        var revokedDuplicates = 0
        for ((grant, _) in arbitration.permittingGrants) {
            if (!grant.subject.matches(winner.subject) || grant.grantId != winner.grantId) {
                if (!revokeOriginal(grant)) return unavailable(removedStaleDenies, revokedDuplicates)
                revokedDuplicates++
            }
        }
        val saved = saveReplacement(tightened) ?: return unavailable(removedStaleDenies, revokedDuplicates)
        pauseStore?.forget(winner.guidePauseKey())
        val savedGuide = requireNotNull(GuideGrant.fromMobileGrant(saved, nowWallMs = nowWallMs))
        val health =
            if (wasStopped) {
                PhoneControlGrantHealth.StoppedByUser
            } else {
                PhoneControlGrantHealth.FullActive
            }
        return ScreenControlReconcileResult(
            health = health,
            activeGrant = saved,
            activeGuide = savedGuide,
            tightenedLegacySystemUi = true,
            removedStaleDenies = removedStaleDenies,
            revokedDuplicates = revokedDuplicates,
        )
    }

    if (isFull) {
        val wasStopped = stoppedKeyCheck(winner, winnerGuide)
        if (winner.subject.matches(primarySubject)) {
            var removedStaleDenies = 0
            for (deny in arbitration.activeDenies) {
                if (!revokeOriginal(deny)) return unavailable(removedStaleDenies, 0)
                removedStaleDenies++
            }
            var revokedDuplicates = 0
            for ((grant, _) in arbitration.permittingGrants) {
                if (!grant.subject.matches(winner.subject) || grant.grantId != winner.grantId) {
                    if (!revokeOriginal(grant)) return unavailable(removedStaleDenies, revokedDuplicates)
                    revokedDuplicates++
                }
            }
            val health =
                if (wasStopped) {
                    PhoneControlGrantHealth.StoppedByUser
                } else {
                    PhoneControlGrantHealth.FullActive
                }
            return ScreenControlReconcileResult(
                health = health,
                activeGrant = winner,
                activeGuide = winnerGuide,
                tightenedLegacySystemUi = false,
                removedStaleDenies = removedStaleDenies,
                revokedDuplicates = revokedDuplicates,
            )
        }

        // Winning full grant sits on a sibling subject; converge it cleanly onto primarySubject.
        if (store.isRetired(primarySubject)) {
            return ScreenControlReconcileResult(
                health = PhoneControlGrantHealth.Inactive,
                activeGrant = null,
                activeGuide = null,
                tightenedLegacySystemUi = false,
                removedStaleDenies = 0,
                revokedDuplicates = 0,
            )
        }
        val targetGrantId =
            if (store.grantById(primarySubject, winner.grantId) == null) {
                winner.grantId
            } else {
                grantIdProvider()
            }
        val migrated =
            winner.copy(
                grantId = targetGrantId,
                subject = primarySubject,
                revokedAtWallMs = null,
                consumedAtWallMs = null,
                revocationGeneration = 0L,
            )
        val migratedGuide = requireNotNull(GuideGrant.fromMobileGrant(migrated, nowWallMs = nowWallMs))
        if (wasStopped && !onPreserveStopped(winner, winnerGuide, migrated, migratedGuide)) {
            return unavailable(0, 0)
        }
        var removedStaleDenies = 0
        for (deny in arbitration.activeDenies) {
            if (deny.subject.matches(primarySubject)) {
                if (!revokeOriginal(deny)) return unavailable(removedStaleDenies, 0)
                removedStaleDenies++
            }
        }
        var revokedDuplicates = 0
        for ((grant, _) in arbitration.permittingGrants) {
            if (grant.subject.matches(primarySubject)) {
                if (!revokeOriginal(grant)) return unavailable(removedStaleDenies, revokedDuplicates)
                revokedDuplicates++
            }
        }
        val saved = saveReplacement(migrated) ?: return unavailable(removedStaleDenies, revokedDuplicates)
        val savedGuide = requireNotNull(GuideGrant.fromMobileGrant(saved, nowWallMs = nowWallMs))
        for (deny in arbitration.activeDenies) {
            if (!deny.subject.matches(primarySubject)) {
                if (!revokeOriginal(deny)) {
                    revokeOriginal(saved)
                    return unavailable(removedStaleDenies, revokedDuplicates)
                }
                removedStaleDenies++
            }
        }
        for ((grant, _) in arbitration.permittingGrants) {
            if (!grant.subject.matches(primarySubject)) {
                if (!revokeOriginal(grant)) {
                    revokeOriginal(saved)
                    return unavailable(removedStaleDenies, revokedDuplicates)
                }
                revokedDuplicates++
            }
        }
        pauseStore?.forget(winner.guidePauseKey())
        val health =
            if (wasStopped) {
                PhoneControlGrantHealth.StoppedByUser
            } else {
                PhoneControlGrantHealth.FullActive
            }
        return ScreenControlReconcileResult(
            health = health,
            activeGrant = saved,
            activeGuide = savedGuide,
            tightenedLegacySystemUi = false,
            removedStaleDenies = removedStaleDenies,
            revokedDuplicates = revokedDuplicates,
        )
    }

    // LegacyRestricted: never silently widen or migrate; temporary, stopped, or ineligible grants never revoke denies or persistent grants.
    val wasStopped = stoppedKeyCheck(winner, winnerGuide)
    val winnerIsTemporary =
        winner.duration == MobileGrantDuration.DURING_TASK ||
            winner.duration == MobileGrantDuration.TIMED_CUSTOM
    var removedStaleDenies = 0
    if (!wasStopped && !winnerIsTemporary && !winner.dataScope.allowSystemUiControl) {
        for (deny in arbitration.activeDenies) {
            if (!deny.subject.matches(winner.subject) && deny.createdAtWallMs < winner.createdAtWallMs) {
                if (!revokeOriginal(deny)) return unavailable(removedStaleDenies, 0)
                removedStaleDenies++
            }
        }
    }
    var revokedDuplicates = 0
    if (!wasStopped && !winner.dataScope.allowSystemUiControl) {
        val winnerIsDuringTask = winner.duration == MobileGrantDuration.DURING_TASK
        for ((grant, _) in arbitration.permittingGrants) {
            if (grant.subject.matches(winner.subject) && grant.grantId == winner.grantId) continue
            // A temporary DURING_TASK/TIMED_CUSTOM grant must never permanently revoke persistent or task-bound grants.
            val protectedByTemporaryWinner =
                grant.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED ||
                    grant.duration == MobileGrantDuration.DURING_TASK
            if (winnerIsTemporary && protectedByTemporaryWinner) continue
            if (winnerIsDuringTask && grant.duration != MobileGrantDuration.DURING_TASK) continue
            if (grant.createdAtWallMs > winner.createdAtWallMs) continue
            if (!revokeOriginal(grant)) return unavailable(removedStaleDenies, revokedDuplicates)
            revokedDuplicates++
        }
    }
    return ScreenControlReconcileResult(
        health = PhoneControlGrantHealth.LegacyRestricted,
        activeGrant = winner,
        activeGuide = winnerGuide,
        tightenedLegacySystemUi = false,
        removedStaleDenies = removedStaleDenies,
        revokedDuplicates = revokedDuplicates,
    )
}
