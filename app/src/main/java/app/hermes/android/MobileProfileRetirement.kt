package app.hermes.android

import android.content.Context

/** Account identity includes the exact Dashboard origin, auth provider and user id. */
internal class MobileProfileExit(
    site: String,
    val owner: String,
    private val removes: (String) -> Boolean,
) {
    val origin = site.trimEnd('/')

    init {
        require(origin.isNotBlank() && owner.isNotBlank())
    }

    fun matches(subject: MobileGrantSubject) =
        subject.normalizedOrigin == origin && subject.accountIdentity == owner && removes(subject.botProfile)

    fun removesProfile(profile: String) = removes(profile)
}

/**
 * Existing foreground sessions may be using a different Api instance than the roster observer.
 * Reuse PhoneProfileAccess to fence late callbacks across those families as well.
 */
internal object MobileProfileSessions {
    private val live = mutableMapOf<Triple<String, String, String>, PhoneProfileAccess>()

    @Synchronized
    fun capture(
        site: String,
        owner: String,
        profile: String,
    ) = live.getOrPut(Triple(site.trimEnd('/'), owner, profile)) { PhoneProfileAccess() }

    fun retire(exit: MobileProfileExit) {
        val ended =
            synchronized(this) {
                live.keys
                    .filter { it.first == exit.origin && it.second == exit.owner && exit.removesProfile(it.third) }
                    .mapNotNull { live.remove(it) }
            }
        ended.forEach(PhoneProfileAccess::revoke)
    }
}

/** Durable grant and runtime cleanup are separate from upstream device withdrawal. Never send a withdrawal here. */
internal fun retireMobileSubjects(
    exit: MobileProfileExit,
    store: MobileGrantStore,
    metadata: ConnectorBindingMetadataStore,
    registrations: Collection<MobileGrantSubject> = emptyList(),
    clearRegistration: (MobileGrantSubject) -> Unit = {},
) {
    MobileProfileSessions.retire(exit)
    val coordinator = MobileExecutionCoordinator(store)
    var issue: Exception? = null

    fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            if (issue == null) issue = failure
        }
    }
    // An unreadable registration or metadata index must not skip cancellation of known work.
    val candidates =
        buildSet {
            addAll(registrations)
            attempt { addAll(store.registeredSubjects()) }
            attempt { metadata.load()?.toSubject()?.let(::add) }
            MobileConnectorBackgroundRegistry.currentBinding()?.subject?.let(::add)
        }.filter(exit::matches).distinctBy { it.storageKey() }
    for (subject in candidates) {
        attempt { coordinator.retireSubject(subject) }
        attempt { clearRegistration(subject) }
        attempt {
            MobileConnectorBackgroundRegistry.clearBinding(subject = subject, metadataStore = metadata)
            check(metadata.load()?.toSubject()?.matches(subject) != true)
        }
    }
    issue?.let { throw it }
}

internal fun Context.retireMobileProfiles(
    exit: MobileProfileExit,
    retainedProfiles: Collection<String>? = null,
    removedProfiles: Collection<String> = emptyList(),
    onReminderFailure: () -> Unit = {},
) {
    val app = applicationContext
    val registration = app.accountPreferences("calendar_registration", exit.owner)
    val folderProfiles = linkedSetOf<String>()
    removedProfiles.filter(exit::removesProfile).forEach(folderProfiles::add)
    val known =
        registration.all.mapNotNull { (key, raw) ->
            if (!key.startsWith("current:")) return@mapNotNull null
            val profile = key.removePrefix("current:")
            if (nativeProfileName.matches(profile) && exit.removesProfile(profile)) {
                folderProfiles += profile
            }
            val device = (raw as? String)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val state = registration.getString("$key:state", null)
            val hasPending = registration.contains("$key:pending")
            if (!nativeProfileName.matches(profile) ||
                !exit.removesProfile(profile) ||
                state == "retired" ||
                (state == "withdrawn" && !hasPending)
            ) {
                return@mapNotNull null
            }
            MobileGrantSubject(exit.origin, exit.owner, device, profile)
        }
    val store = MobileGrantStore.forContext(app)
    val metadata = ConnectorBindingMetadataStore.forContext(app)
    var issue: Exception? = null

    fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            if (issue == null) issue = failure
            if (failure is ReminderCancellationNotSaved) onReminderFailure()
        }
    }
    attempt {
        retireMobileSubjects(exit, store, metadata, known) { subject ->
            folderProfiles += subject.botProfile
            val key = "current:${subject.botProfile}"
            synchronized(registration) {
                if (registration.getString(key, null) != subject.deviceId) return@synchronized
                val pending = registration.getString("$key:pending", null)
                if (pending != null) {
                    // No old receipt may be delivered to a later Bot under the same id.
                    store.recordRevokedRequests(subject, pending.lines().map { it.substringBefore(':') })
                }
                val fields =
                    mutableMapOf<String, Any?>(
                        "$key:state" to "retired",
                        "$key:paused" to null,
                        "$key:pending" to null,
                        "$key:receipt_epoch" to
                            java.util.UUID
                                .randomUUID()
                                .toString(),
                        "$key:retired_unverified" to (pending != null),
                    )
                check(registration.commitOrRestore(fields))
                MobileRegistration.notifyChanged()
            }
        }
    }
    // A tentative Bot edit can fail without changing the directory. Only retire alarms on a confirmed exit.
    if (retainedProfiles != null) attempt { MobileReminders(app).retire(exit) }
    // Independently revoke shared folders for unpaired Bots too so same-name rebuilds never inherit folder access.
    val folders = PhoneFolders(app)
    if (retainedProfiles != null) {
        attempt { folders.retainProfiles(exit.owner, retainedProfiles.filterNot(exit::removesProfile)) }
    } else {
        attempt { folders.revokeMatchingProfiles(exit.owner, exit::removesProfile) }
        for (profile in folderProfiles) {
            attempt { folders.revokeProfile(exit.owner, profile) }
        }
    }
    issue?.let { throw it }
}

/**
 * A previous teardown may have failed after only one of the registration and policy stores
 * was written. A receipt from that login must still result in an empty registration.
 */
internal fun MobileGrantStore.resetRetiredPairing(
    subject: MobileGrantSubject,
    retiredRegistration: Boolean,
): Boolean {
    if (!retiredRegistration && !isRetired(subject)) return false
    MobileExecutionCoordinator(this).retireSubject(subject)
    check(isRetired(subject) && activeGrantsFor(subject).isEmpty())
    return true
}

/** Explicit Stop on an unpaired Bot must never clear a different account's live or persisted binding. */
internal fun Context.stopMobileProfile(
    account: DashboardAccount,
    profile: String,
    clearPersisted: Boolean = true,
) {
    val target = MobileProfileExit(account.api.origin.toString(), account.storage.identity) { it == profile }
    val metadata = ConnectorBindingMetadataStore.forContext(this)
    synchronized(MobileConnectorBackgroundRegistry) {
        val existing = MobileConnectorBackgroundRegistry.currentBinding()?.subject
        if (clearPersisted) {
            metadata
                .load()
                ?.toSubject()
                ?.takeIf(target::matches)
                ?.let { metadata.clear(it) }
        }
        if (existing != null && target.matches(existing)) {
            MobileGrantStore.forContext(this).bumpSessionEpoch(existing)
            MobileConnectorBackgroundRegistry.clearBinding(
                existing,
                metadataStore = metadata,
                clearPersisted = clearPersisted,
            )
            MobileConnectorBackgroundService.stop(this)
        } else {
            runCatching {
                val reg = MobileRegistration(this, account.storage, profile, false)
                val deviceId = reg.activeDeviceId ?: return@runCatching
                val subject =
                    MobileGrantSubject(
                        serverOrigin =
                            account.api.origin
                                .toString()
                                .removeSuffix("/"),
                        accountIdentity = account.storage.identity,
                        deviceId = deviceId,
                        botProfile = profile,
                    )
                MobileGrantStore.forContext(this).bumpSessionEpoch(subject)
                MobileConnectorBackgroundRegistry.invalidateStartIntents(subject)
            }
        }
    }
}
