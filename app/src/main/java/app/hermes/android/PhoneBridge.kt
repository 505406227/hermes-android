package app.hermes.android

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.system.Os
import app.hermes.android.gateway.IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE
import app.hermes.android.gateway.LocalCalendarBridgeProtocol
import app.hermes.android.gateway.LocalCalendarOwnership
import app.hermes.android.gateway.LocalCalendarResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class PhoneProtocol(
    val supported: Boolean,
    val profiles: Boolean,
    val connections: Boolean,
    val allowlist: Boolean = false,
) {
    fun addressedTo(
        expected: String,
        claimed: Any?,
    ): Boolean {
        if (!supported || !profiles || !connections || !allowlist) return false
        return claimed is String && claimed == expected
    }

    fun accepts(
        expected: String,
        claimed: Any?,
    ): Boolean = addressedTo(expected, claimed)

    fun describe(
        access: PhoneBridgeAccess,
        profile: String,
    ): JSONObject {
        check(access.hasDeviceBridge) {
            "Plugin-only access must not declare a UserDeviceDescriptor"
        }
        val kernel = Os.uname()
        check(kernel.sysname == "Linux")
        return JSONObject().apply {
            put("device_id", access.deviceId)
            put("mode", "ask")
            put("os", "linux")
            put("os_version", "Android ${Build.VERSION.RELEASE}")
            put("arch", kernel.machine.take(32))
            put("hostname", "android-phone")
            put("username", "phone")
            put("home", PHONE_HOME)
            put("cwd", PHONE_HOME)
            put("temp_dir", "/tmp")
            put(
                "shell",
                when {
                    access.folder != null ->
                        "just-bash 3.6.5 (virtual Bash, selected folder only, no host execution or network)"
                    access.computer != null ->
                        "Android screen driver only"
                    else ->
                        error("Plugin-only access must not declare a UserDeviceDescriptor")
                },
            )
            put("shell_available", access.folder != null)
            put("computer_use", access.computer != null)
            if (allowlist) put("on_profiles", JSONArray().put(profile))
            if (connections) put("connection_id", access.deviceId)
        }
    }

    companion object {
        fun read(result: JSONObject) =
            PhoneProtocol(
                supported = result.opt("device_bridge") == true,
                profiles = result.opt("device_bridge_profiles") == true,
                connections = result.opt("device_bridge_connections") == true,
                allowlist = result.opt("device_bridge_allowlist") == true,
            )
    }
}

/**
 * Upstream v1.1.2 `gateway/session_plugin_rpc.py:95` sends `plugin.request` scoped by
 * `_plugin_home_scope(owner_home)` without injecting a `profile` key. An omitted `profile`
 * is bound to this per-profile socket; a present mismatched `profile` is always refused.
 */
internal fun JSONObject.matchesPhonePluginScope(
    profile: String,
    session: String,
): Boolean = matchesRequestScope(profile, session) && optJSONObject("params")?.matchesRequestScope(profile, session) == true

internal enum class PhonePlugin(
    val revokedMessage: String,
) {
    CALENDAR(IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE),
    WEEKLY_REMINDER(WeeklyReminderProtocol.ACCESS_UNAVAILABLE),
}

internal fun JSONObject?.phonePlugin(): PhonePlugin? =
    when {
        this == null -> null
        opt("plugin") == LocalCalendarBridgeProtocol.PLUGIN_ID &&
            opt("name") == LocalCalendarBridgeProtocol.CLIENT_REQUEST_NAME -> PhonePlugin.CALENDAR
        opt("plugin") == WeeklyReminderProtocol.PLUGIN_ID &&
            opt("name") == WeeklyReminderProtocol.CLIENT_REQUEST_NAME -> PhonePlugin.WEEKLY_REMINDER
        else -> null
    }

internal data class PhoneCallScope(
    val session: String,
    val epoch: String,
    val run: NativeAdmission,
)

internal data class PhoneBridgeAccess(
    val folder: PhoneFolder?,
    val computer: PhoneComputerAccess?,
    val profileAccess: PhoneProfileAccess,
    val mountedRoots: List<PhoneMountedRoot> = emptyList(),
    val calendarDeviceId: String? = null,
    val weeklyAccess: WeeklyReminderAccess? = null,
) {
    val hasDeviceBridge: Boolean
        get() = folder != null || computer != null

    val hasCalendar: Boolean
        get() = !calendarDeviceId.isNullOrBlank()

    val hasPlugins: Boolean
        get() = hasCalendar || weeklyAccess != null

    // The weekly plugin uses server_requests only. A change to its grant never
    // replaces an otherwise identical bridge, including during ONCE consumption.
    fun sameTransport(next: PhoneBridgeAccess?): Boolean =
        if (next == null) {
            !hasDeviceBridge && !hasCalendar
        } else {
            profileAccess === next.profileAccess &&
                folder == next.folder &&
                mountedRoots == next.mountedRoots &&
                computer == next.computer &&
                calendarDeviceId == next.calendarDeviceId
        }

    val deviceId: String =
        folder?.deviceId
            ?: computer?.deviceId
            ?: calendarDeviceId?.takeIf(String::isNotBlank)
            ?: weeklyAccess?.subject?.deviceId
            ?: error("PhoneBridgeAccess requires device or plugin access")

    val folderBinding: PhoneBridgeFolderBinding?
        get() = folder?.let { PhoneBridgeFolderBinding(it, mountedRoots) }
}

internal fun resolveActiveCalendarSubject(
    owner: String,
    profile: String,
    serverOrigin: String?,
    store: MobileGrantStore,
    nowWallMs: Long = System.currentTimeMillis(),
    localCalendarHandlerEnabled: Boolean = false,
    preferredDeviceId: String? = null,
): MobileGrantSubject? {
    val normalizedOrigin = serverOrigin?.trim()?.removeSuffix("/")?.takeIf { it.isNotBlank() }
    val fallbackId = normalizedOrigin?.let { localCalendarDeterministicDeviceId(it, owner, profile) }
    if (normalizedOrigin != null) {
        if (store.isUnreadable(localCalendarFallbackSubject(owner, profile, normalizedOrigin))) return null
        if (!preferredDeviceId.isNullOrBlank()) {
            if (store.isUnreadable(MobileGrantSubject(normalizedOrigin, owner, preferredDeviceId, profile))) return null
        }
    }
    val scopeSubjects =
        store.registeredSubjects().filter { subject ->
            subject.accountIdentity == owner &&
                subject.botProfile == profile &&
                (normalizedOrigin == null || subject.normalizedOrigin == normalizedOrigin)
        }
    val candidates =
        if (!preferredDeviceId.isNullOrBlank()) {
            scopeSubjects.filter { it.deviceId == preferredDeviceId || (fallbackId != null && it.deviceId == fallbackId) }
        } else {
            scopeSubjects
        }
    // Fail closed if any candidate (fallback or enrolled) is unreadable or holds an active CALENDAR DENY.
    val blocked =
        candidates.any { subject ->
            store.isUnreadable(subject) ||
                store.activeGrantsFor(subject, nowWallMs).any {
                    it.capability == MobileCapability.CALENDAR && it.duration == MobileGrantDuration.DENY
                }
        }
    if (blocked) return null
    val matching =
        candidates.filter { subject ->
            store.activeGrantsFor(subject, nowWallMs).any {
                it.capability == MobileCapability.CALENDAR && it.isPermittingAt(nowWallMs, localCalendarHandlerEnabled)
            }
        }
    if (matching.isEmpty()) return null
    if (matching.size == 1) return matching.single()
    if (!preferredDeviceId.isNullOrBlank()) {
        matching.firstOrNull { it.deviceId == preferredDeviceId }?.let { return it }
    }
    if (fallbackId != null) {
        matching.firstOrNull { it.deviceId != fallbackId }?.let { return it }
    }
    return matching.firstOrNull()
}

internal fun calendarDeviceIdForSubject(subject: MobileGrantSubject): String =
    subject.deviceId.takeIf(String::isNotBlank) ?: phoneTextDigest("calendar\u0000${subject.storageKey()}").take(32)

internal fun localCalendarDeterministicDeviceId(
    serverOrigin: String,
    owner: String,
    profile: String,
): String {
    val normalizedOrigin = serverOrigin.trim().removeSuffix("/")
    return phoneTextDigest("local-calendar\u0000$normalizedOrigin\u0000$owner\u0000$profile").take(32)
}

internal fun localCalendarFallbackSubject(
    owner: String,
    profile: String,
    serverOrigin: String,
): MobileGrantSubject {
    val normalizedOrigin = serverOrigin.trim().removeSuffix("/")
    return MobileGrantSubject(
        serverOrigin = normalizedOrigin,
        accountIdentity = owner,
        deviceId = localCalendarDeterministicDeviceId(normalizedOrigin, owner, profile),
        botProfile = profile,
    )
}

/**
 * Resolves or provisions the deterministic local on-device [MobileGrantSubject] so unpaired
 * on-device calendar-only users (`api.phone != null`) can configure calendar grants without
 * `CONNECTOR_V2` pairing, matching [resolveActiveCalendarSubject] identically.
 */
internal fun resolveLocalCalendarGrantSubject(
    owner: String,
    profile: String,
    serverOrigin: String,
    store: MobileGrantStore,
    nowWallMs: Long = System.currentTimeMillis(),
): MobileGrantSubject {
    resolveActiveCalendarSubject(
        owner = owner,
        profile = profile,
        serverOrigin = serverOrigin,
        store = store,
        nowWallMs = nowWallMs,
        localCalendarHandlerEnabled = true,
    )?.let { return it }
    val normalizedOrigin = serverOrigin.trim().removeSuffix("/")
    store
        .registeredSubjects()
        .firstOrNull { subject ->
            subject.accountIdentity == owner &&
                subject.botProfile == profile &&
                subject.normalizedOrigin == normalizedOrigin
        }?.let { return it }
    return localCalendarFallbackSubject(owner, profile, normalizedOrigin)
}

private val LOCAL_CALENDAR_MIGRATION_LOCK = Any()

internal fun deterministicMigratedCalendarGrantId(
    legacyDeviceId: String,
    sourceGrantId: String,
): String =
    if (sourceGrantId.startsWith("migrated-local-cal-")) {
        sourceGrantId
    } else {
        "migrated-local-cal-${phoneTextDigest("$legacyDeviceId\u0000$sourceGrantId").take(24)}"
    }

/**
 * Consolidates pre-existing `CALENDAR` grants (including `DENY` rules) stored under the unpaired
 * deterministic fallback subject into the newly paired [enrolledSubject] for the exact same
 * `(accountIdentity, botProfile, normalizedOrigin)`, using a single process-wide lock and
 * deterministic origin-keyed IDs so repeats, mid-exit retries, and concurrent runs cannot
 * duplicate a grant or resurrect a revoked grant.
 */
internal fun consolidateLocalCalendarGrantsIntoEnrolled(
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator?,
    enrolledSubject: MobileGrantSubject,
    nowWallMs: Long = System.currentTimeMillis(),
): Int =
    synchronized(LOCAL_CALENDAR_MIGRATION_LOCK) {
        val owner = enrolledSubject.accountIdentity
        val profile = enrolledSubject.botProfile
        val origin = enrolledSubject.normalizedOrigin
        val fallbackDeviceId = localCalendarDeterministicDeviceId(origin, owner, profile)
        if (enrolledSubject.deviceId == fallbackDeviceId) return@synchronized 0
        if (store.isUnreadable(enrolledSubject)) {
            throw UnreadableMobileGrantStoreException(enrolledSubject)
        }
        val legacySubjects =
            store.registeredSubjects().filter { candidate ->
                candidate.accountIdentity == owner &&
                    candidate.botProfile == profile &&
                    candidate.normalizedOrigin == origin &&
                    candidate.deviceId == fallbackDeviceId
            }
        if (legacySubjects.isEmpty()) return@synchronized 0
        legacySubjects.firstOrNull { store.isUnreadable(it) }?.let { unreadable ->
            throw UnreadableMobileGrantStoreException(unreadable)
        }
        val revokeGrant: (MobileGrantSubject, String, Long) -> Unit =
            if (coordinator != null) {
                { subject, grantId, at -> coordinator.revokeGrant(subject, grantId, at) }
            } else {
                { subject, grantId, at -> store.revokeGrant(subject, grantId, at) }
            }
        val existingById =
            store
                .grantsFor(enrolledSubject, includeInactive = true, nowWallMs = nowWallMs)
                .associateBy { it.grantId }
                .toMutableMap()
        var migrated = 0
        for (legacy in legacySubjects) {
            val activeCalendarGrants =
                store
                    .activeGrantsFor(legacy, nowWallMs)
                    .filter { it.capability == MobileCapability.CALENDAR }
            for (grant in activeCalendarGrants) {
                val targetGrantId = deterministicMigratedCalendarGrantId(legacy.deviceId, grant.grantId)
                if (targetGrantId in existingById) {
                    // Already migrated (mid-exit crash recovery) or previously revoked (never resurrect).
                    revokeGrant(legacy, grant.grantId, nowWallMs)
                    continue
                }
                val copied =
                    grant.copy(
                        grantId = targetGrantId,
                        subject = enrolledSubject,
                    )
                store.upsert(copied)
                try {
                    revokeGrant(legacy, grant.grantId, nowWallMs)
                } catch (err: Throwable) {
                    if (grant.duration != MobileGrantDuration.DENY) {
                        runCatching { revokeGrant(enrolledSubject, targetGrantId, nowWallMs) }
                    }
                    throw err
                }
                existingById[targetGrantId] = copied
                migrated++
            }
        }
        migrated
    }

internal fun revokeLocalCalendarFallbackGrants(
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator?,
    enrolledSubject: MobileGrantSubject,
    nowWallMs: Long = System.currentTimeMillis(),
) {
    synchronized(LOCAL_CALENDAR_MIGRATION_LOCK) {
        val fallback =
            localCalendarFallbackSubject(
                enrolledSubject.accountIdentity,
                enrolledSubject.botProfile,
                enrolledSubject.normalizedOrigin,
            )
        if (fallback.deviceId == enrolledSubject.deviceId) return
        val hasActive =
            store
                .activeGrantsFor(fallback, nowWallMs)
                .any { it.capability == MobileCapability.CALENDAR }
        if (hasActive || store.isUnreadable(fallback)) {
            if (coordinator != null) {
                coordinator.revokeCapability(fallback, MobileCapability.CALENDAR, nowWallMs)
            } else {
                store.revokeCapability(fallback, MobileCapability.CALENDAR, nowWallMs)
            }
        }
    }
}

internal interface PhoneExecution {
    suspend fun execute(
        command: String,
        cwd: String?,
        input: String?,
        seconds: Int,
    ): JSONObject

    suspend fun dispose()
}

internal class PhoneEndpoint(
    val context: Context,
    val owner: String,
    val profile: String,
    val selected: () -> Boolean,
    val profileAccess: () -> PhoneProfileAccess,
    val selectedFast: () -> Boolean,
    val serverOrigin: String? = null,
    private val calendarSubjectProvider: () -> MobileGrantSubject? = {
        resolveActiveCalendarSubject(owner, profile, serverOrigin, MobileGrantStore.forContext(context))
    },
    private val calendarHandler: (suspend (LocalCalendarOwnership, JSONObject, () -> Boolean) -> LocalCalendarResponse)? = null,
    private val inForegroundProvider: () -> Boolean = { AndroidUpdates.isAppProcessForeground(context) },
    internal val weeklyReminder: LocalWeeklyReminderRoute? = null,
) {
    val folders = PhoneFolders(context)

    fun supports(plugin: PhonePlugin): Boolean =
        when (plugin) {
            PhonePlugin.CALENDAR -> calendarHandler != null
            PhonePlugin.WEEKLY_REMINDER -> weeklyReminder != null
        }

    fun weeklyAccess(): WeeklyReminderAccess? =
        weeklyReminder?.access()?.takeIf { access ->
            val subject = access.subject
            subject.botProfile == profile &&
                subject.accountIdentity == owner &&
                subject.normalizedOrigin == serverOrigin?.trim()?.removeSuffix("/")
        }

    fun reminderChanges() =
        callbackFlow<Unit> {
            val subscription =
                MobileGrantStore.forContext(context).addListener { changed ->
                    if (changed == null || changed.accountIdentity == owner && changed.botProfile == profile) trySend(Unit)
                }
            // StateFlow also supplies the initial check, after installing the grant listener.
            try {
                MobileRegistration.revision.collect { trySend(Unit) }
            } finally {
                subscription.close()
            }
        }.conflate()

    fun access(): PhoneBridgeAccess? {
        val period = profileAccess()
        if (!selected() || !period.current) return null
        val binding = folders.resolveBridgeBinding(owner, profile, serverOrigin, MobileGrantStore.forContext(context))
        val computer = PhoneComputerAccess.lookup(owner, profile)
        val calendarDeviceId =
            if (calendarHandler != null) calendarSubjectProvider()?.let(::calendarDeviceIdForSubject) else null
        val weekly = weeklyAccess()
        if (!period.current || !selected()) return null
        if (binding == null && computer == null && calendarDeviceId == null && weekly == null) return null
        return PhoneBridgeAccess(
            folder = binding?.primary,
            computer = computer,
            profileAccess = period,
            mountedRoots = binding?.mountedRoots.orEmpty(),
            calendarDeviceId = calendarDeviceId,
            weeklyAccess = weekly,
        )
    }

    fun connect(
        access: PhoneBridgeAccess,
        protocol: PhoneProtocol,
        parent: CoroutineScope,
        session: (String) -> PhoneCallScope?,
        send: (JSONObject) -> Unit,
        replyLock: Any = Any(),
        sendCommittedCalendar: ((JSONObject) -> Unit)? = null,
    ): PhoneBridge {
        val bridgeId = PhoneBridge.nextId()
        return PhoneBridge(
            access.deviceId,
            profile,
            protocol,
            parent,
            phoneLock = AndroidPhoneLock(context),
            profileAccess = access.profileAccess,
            current = {
                selected() &&
                    (
                        access.folder == null ||
                            folders.resolveBridgeBinding(owner, profile, serverOrigin, MobileGrantStore.forContext(context)) ==
                            access.folderBinding
                    ) &&
                    (access.computer == null || access.computer === PhoneComputerAccess.lookup(owner, profile)) &&
                    (
                        !access.hasCalendar ||
                            calendarSubjectProvider()?.let(::calendarDeviceIdForSubject) == access.calendarDeviceId
                    )
            },
            scope = session,
            canWrite = access.folder?.edit == true,
            approve = { request, deadline ->
                val binding = access.folderBinding
                when {
                    binding == null -> false
                    binding.mountedRoots.isNotEmpty() && request.path == null ->
                        PhonePermissions.askMultiRoot(binding.mountedRoots, request, deadline)
                    binding.mountedRoots.isNotEmpty() -> {
                        val resolved = resolveMountedTarget(binding, request.path) ?: return@PhoneBridge false
                        val relPath = resolved.second ?: return@PhoneBridge false
                        val scoped = request.scopedToRoot(relPath) ?: return@PhoneBridge false
                        val exists =
                            if (request.tool == "write_file") {
                                folders.fileExists(resolved.first, relPath)
                            } else {
                                null
                            }
                        PhonePermissions.ask(resolved.first, scoped, deadline, targetExists = exists)
                    }
                    else -> {
                        val exists =
                            if (request.tool == "write_file" && request.path != null) {
                                folders.fileExists(binding.primary, request.path)
                            } else {
                                null
                            }
                        PhonePermissions.ask(binding.primary, request, deadline, targetExists = exists)
                    }
                }
            },
            computer = access.computer?.let { c -> { scope, detail, valid -> c.executionResult(scope, detail, valid, bridgeId) } },
            onComputerTurnEnded = access.computer?.let { it::notifyTurnEnded },
            bridgeId = bridgeId,
            onPhone = { scope, call, name ->
                phoneToolExecution(context, owner, profile, scope, call, name)
            },
            clock = SystemClock::elapsedRealtime,
            create = { request, deadline, allowed ->
                val folder = requireNotNull(access.folder)
                val shell =
                    PhoneShell(
                        context = context,
                        folder = folder,
                        request = request,
                        allowed = allowed,
                        mountedRoots = access.mountedRoots,
                    ) { write ->
                        PhonePermissions.save(write.targetFolder ?: folder, write, deadline)
                    }
                object : PhoneExecution {
                    override suspend fun execute(
                        command: String,
                        cwd: String?,
                        input: String?,
                        seconds: Int,
                    ) = shell.exec(command, cwd, input, seconds)

                    override suspend fun dispose() = shell.dispose()
                }
            },
            replyLock = replyLock,
            send = send,
            authorizeLease = { callScope, requestId, request, deadline, onRevoked ->
                val binding = access.folderBinding ?: return@PhoneBridge null
                if (binding.mountedRoots.isNotEmpty() && request.path == null) {
                    PhonePermissions.beginMultiRootAccess(
                        roots = binding.mountedRoots,
                        access = request,
                        deadline = deadline,
                        requestId = requestId,
                        onRevoked = onRevoked,
                        sessionId = callScope.session,
                    )
                } else {
                    val (targetFolder, scopedRequest, targetExists) =
                        if (binding.mountedRoots.isNotEmpty() && request.path != null) {
                            val resolved = resolveMountedTarget(binding, request.path) ?: return@PhoneBridge null
                            val relPath = resolved.second ?: return@PhoneBridge null
                            val scoped = request.scopedToRoot(relPath) ?: return@PhoneBridge null
                            val exists =
                                if (request.tool == "write_file") {
                                    folders.fileExists(resolved.first, relPath)
                                } else {
                                    null
                                }
                            Triple(resolved.first, scoped, exists)
                        } else {
                            val exists =
                                if (request.tool == "write_file" && request.path != null) {
                                    folders.fileExists(binding.primary, request.path)
                                } else {
                                    null
                                }
                            Triple(binding.primary, request, exists)
                        }
                    PhonePermissions.beginAccess(
                        folder = targetFolder,
                        access = scopedRequest,
                        deadline = deadline,
                        requestId = requestId,
                        onRevoked = onRevoked,
                        sessionId = callScope.session,
                        targetExists = targetExists,
                    )
                }
            },
            createExecution = { callScope, request, deadline, allowed, onRevoked ->
                val folder = requireNotNull(access.folder)
                val activeSaveLease = PhoneSaveLeaseHolder()
                val shell =
                    PhoneShell(
                        context = context,
                        folder = folder,
                        request = request,
                        allowed = { allowed() && activeSaveLease.isStillValid() },
                        mountedRoots = access.mountedRoots,
                    ) { write ->
                        val saveLease =
                            PhonePermissions.beginSave(
                                folder = write.targetFolder ?: folder,
                                write = write,
                                deadline = deadline,
                                onRevoked = onRevoked,
                                sessionId = callScope.session,
                            )
                        if (!saveLease.allowed) {
                            false
                        } else {
                            activeSaveLease.install(saveLease)
                        }
                    }
                object : PhoneExecution {
                    override suspend fun execute(
                        command: String,
                        cwd: String?,
                        input: String?,
                        seconds: Int,
                    ): JSONObject {
                        var succeeded = false
                        var failureMessage: String? = null
                        try {
                            val output = shell.exec(command, cwd, input, seconds)
                            succeeded = true
                            return output
                        } catch (error: Throwable) {
                            failureMessage = error.message
                            throw error
                        } finally {
                            activeSaveLease.finishExecution(succeeded, failureMessage)
                        }
                    }

                    override suspend fun dispose() {
                        activeSaveLease.dispose()
                        shell.dispose()
                    }
                }
            },
            deviceBridgeEnabled = access.hasDeviceBridge,
            calendarEnabled = access.hasCalendar,
            calendarHandler = calendarHandler,
            calendarSubject = calendarSubjectProvider,
            inForegroundProvider = inForegroundProvider,
            sendCommittedCalendar = sendCommittedCalendar,
            accountCurrent = selectedFast,
            weeklyReminder = weeklyReminder,
            weeklyAccess = access.weeklyAccess,
        )
    }
}

internal class PhoneSaveLeaseHolder(
    private val complete: (requestId: String, succeeded: Boolean, summary: String, error: String?) -> Unit =
        { requestId, succeeded, summary, error ->
            PhonePermissions.completeExecution(
                requestId = requestId,
                succeeded = succeeded,
                summary = summary,
                error = error,
            )
        },
) {
    private val active = AtomicReference<PhoneFileExecutionLease?>(null)
    private val disposed = AtomicBoolean(false)

    fun isStillValid(): Boolean = !disposed.get() && active.get()?.isStillValid() != false

    fun install(lease: PhoneFileExecutionLease): Boolean {
        if (disposed.get()) {
            complete(lease.requestId, false, "", "文件操作已结束或被撤销")
            return false
        }
        val previous = active.getAndSet(lease)
        if (previous != null && previous.requestId != lease.requestId) {
            complete(previous.requestId, false, "", "文件保存被新操作替代")
        }
        if (disposed.get()) {
            active.getAndSet(null)?.let { drained ->
                complete(drained.requestId, false, "", "文件操作已结束或被撤销")
            }
            return false
        }
        return lease.isStillValid()
    }

    fun finishExecution(
        succeeded: Boolean,
        failureMessage: String?,
    ) {
        active.getAndSet(null)?.let { lease ->
            complete(
                lease.requestId,
                succeeded,
                if (succeeded) "已保存手机文件" else "",
                if (succeeded) null else (failureMessage ?: "文件保存未完成"),
            )
        }
    }

    fun dispose() {
        disposed.set(true)
        active.getAndSet(null)?.let { lease ->
            complete(lease.requestId, false, "", "文件操作已结束或被撤销")
        }
    }
}

private const val GRANT_TTL_MS = 180_000L

// 7 min: covers upstream 300s approval wait + 90s exec timeout + 30s margin.
private const val COMPUTER_USE_GRANT_TTL_MS = 420_000L
private const val AUTHORIZE_WAIT_TIMEOUT_MS = 120_000L
private const val MAX_REVOKED_REASONS = 256

internal const val PHONE_OUTCOME_EXPLICIT_DENIED_CODE = "not_allowed"
internal const val PHONE_OUTCOME_EXPLICIT_DENIED_REASON = "Not authorized on this phone"
internal const val PHONE_OUTCOME_EXPIRED_CODE = "expired"
internal const val PHONE_OUTCOME_APPROVAL_TIMEOUT_REASON = "Approval timed out before execution"
internal const val PHONE_OUTCOME_GRANT_EXPIRED_REASON = "Phone approval expired before execution"
internal const val PHONE_OUTCOME_INVALID_CODE = "invalid_or_unavailable"
internal const val PHONE_OUTCOME_INVALID_REASON = "Phone approval is invalid or unavailable"
internal const val PHONE_OUTCOME_UNKNOWN_CODE = "outcome_unknown"
internal const val PHONE_OUTCOME_UNKNOWN_REASON = "outcome_unknown: execution started before interruption or invalidation"

internal enum class PhoneBridgeDiagnosticEvent {
    CALL_ID_REPLAY,
    GRANT_LIMIT_EXCEEDED,
    GRANT_NOT_FOUND_OR_MISMATCH,
    GRANT_TTL_REVOKED,
    GRANT_INVALID_AT_EXEC,
    OUTCOME_UNKNOWN,
}

/** One physical socket and one profile. A tool grant covers that tool's setup and exec scripts, never the next call. */
internal class PhoneBridge(
    private val device: String,
    private val profile: String,
    private val protocol: PhoneProtocol,
    parent: CoroutineScope,
    private val phoneLock: PhoneLock,
    private val profileAccess: PhoneProfileAccess,
    private val current: () -> Boolean,
    private val scope: (String) -> PhoneCallScope?,
    private val canWrite: Boolean,
    private val approve: suspend (PhoneFileRequest, Long) -> Boolean,
    private val onPhone: (PhoneCallScope, String, String) -> (Boolean) -> Unit,
    private val clock: () -> Long,
    private val create: (PhoneFileRequest, Long, () -> Boolean) -> PhoneExecution,
    private val send: (JSONObject) -> Unit,
    private val computer: ((PhoneCallScope, String, () -> Boolean) -> PhoneComputerParseResult)? = null,
    private val replyLock: Any = Any(),
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val authorizeLease: (suspend (PhoneCallScope, String, PhoneFileRequest, Long, () -> Unit) -> PhoneFileExecutionLease?)? = null,
    private val createExecution: ((PhoneCallScope, PhoneFileRequest, Long, () -> Boolean, () -> Unit) -> PhoneExecution)? = null,
    private val deviceBridgeEnabled: Boolean = true,
    private val calendarEnabled: Boolean = false,
    private val calendarHandler: (suspend (LocalCalendarOwnership, JSONObject, () -> Boolean) -> LocalCalendarResponse)? = null,
    private val calendarSubject: (() -> MobileGrantSubject?)? = null,
    private val inForegroundProvider: () -> Boolean = { false },
    private val sendCommittedCalendar: ((JSONObject) -> Unit)? = null,
    private val accountCurrent: (() -> Boolean)? = null,
    private val onComputerTurnEnded: ((String?, PhoneCallScope?, Long) -> Unit)? = null,
    val bridgeId: Long = nextId(),
    private val onDiagnostic: ((PhoneBridgeDiagnosticEvent) -> Unit)? = null,
    private val weeklyReminder: LocalWeeklyReminderRoute? = null,
    @Volatile var weeklyAccess: WeeklyReminderAccess? = null,
) {
    private val supervisor = SupervisorJob(parent.coroutineContext[Job])
    private val tasks = CoroutineScope(supervisor + dispatcher)

    // Replacing a device/calendar declaration must not cancel a reminder after its write.
    // Socket shutdown still cancels these requests, as do turn and profile withdrawal.
    private val weeklyTasks = CoroutineScope(parent.coroutineContext + dispatcher)
    private val grants = ConcurrentHashMap<String, Grant>()
    private val pending = ConcurrentHashMap<String, Pending>()
    private val cancelled = ConcurrentHashMap.newKeySet<Pair<PhoneCallScope, String>>()
    private val seen = ConcurrentHashMap.newKeySet<String>()
    private val started = ConcurrentHashMap.newKeySet<String>()
    private val generation = AtomicLong()

    private enum class RevokeReason {
        EXPIRED,
        INVALID_OR_UNAVAILABLE,
    }

    private class RevokedGrant(
        val owner: PhoneCallScope,
        val reason: RevokeReason,
    )

    private class PhoneBridgeOutcomeException(
        val outcomeCode: String,
        override val message: String,
    ) : RuntimeException(message)

    private val revokedReasons =
        object : LinkedHashMap<String, RevokedGrant>(MAX_REVOKED_REASONS + 1, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RevokedGrant>?): Boolean = size > MAX_REVOKED_REASONS
        }

    private fun rememberRevokedReason(
        grantKey: String,
        owner: PhoneCallScope,
        reason: RevokeReason,
    ) {
        synchronized(revokedReasons) {
            revokedReasons[grantKey] = RevokedGrant(owner, reason)
        }
    }

    private fun lookupRevokedReason(grantKey: String): RevokedGrant? =
        synchronized(revokedReasons) {
            revokedReasons[grantKey]
        }

    private class Pending(
        val session: String,
        val job: Job,
        val generation: Long,
        val execution: Execution?,
        val method: String,
        val pluginOwner: PhoneCallScope? = null,
    )

    private class Execution(
        val grant: Grant,
        val id: String,
        val commandDeadline: PhoneComputerDeadline?,
    )

    init {
        val watcher = phoneLock.observe(::locked)
        val revoke = profileAccess.onRevoked(::profileRevoked)
        supervisor.invokeOnCompletion {
            revoke.dispose()
            watcher.close()
        }
    }

    // The plugin handlers enforce allowScreenLocked per grant.
    private fun locked() {
        val ended = generation.getAndIncrement()
        pending.values.filter { it.pluginOwner == null && it.generation <= ended }.forEach { it.job.cancel() }
        grants.values.filter { it.generation <= ended }.forEach { it.revoke() }
    }

    private fun profileRevoked() {
        generation.incrementAndGet()
        pending.values.forEach { it.job.cancel() }
        grants.values.forEach { it.revoke() }
    }

    private fun calendarLive(): Boolean = supervisor.isActive && profileAccess.current && current()

    private fun live(ticket: Long): Boolean {
        if (!supervisor.isActive || !profileAccess.current || generation.get() != ticket) return false
        if (!phoneLock.unlocked()) {
            locked()
            return false
        }
        return current() && profileAccess.current && generation.get() == ticket
    }

    private fun recordDiagnostic(event: PhoneBridgeDiagnosticEvent) {
        onDiagnostic?.invoke(event)
        runCatching { android.util.Log.d("HermesPhoneBridge", event.name) }.let { Unit }
    }

    private inner class Grant(
        val owner: PhoneCallScope,
        val requestId: String,
        val callId: String,
        val tool: String,
        val generation: Long,
        ttlMs: Long = GRANT_TTL_MS,
    ) {
        val key = UUID.randomUUID().toString()
        private val period = profileAccess
        val deadline = clock() + ttlMs
        lateinit var execution: PhoneExecution
        val executions = ConcurrentHashMap.newKeySet<String>()

        @Volatile
        var fileLease: PhoneFileExecutionLease? = null

        val completedSuccessfully = AtomicBoolean(false)

        fun valid() =
            period.current &&
                supervisor.isActive &&
                grants[key] === this &&
                clock() < deadline &&
                scope(owner.session) == owner &&
                live(generation) &&
                (fileLease?.isStillValid() != false) &&
                protocol.profiles &&
                protocol.connections &&
                protocol.allowlist

        fun revoke(
            except: Job? = null,
            reason: RevokeReason = RevokeReason.INVALID_OR_UNAVAILABLE,
        ) {
            if (!grants.remove(key, this)) return
            val effectiveReason =
                if (reason == RevokeReason.EXPIRED || clock() >= deadline) {
                    RevokeReason.EXPIRED
                } else {
                    reason
                }
            rememberRevokedReason(key, owner, effectiveReason)
            val lease = fileLease
            fileLease = null
            if (lease != null) {
                val ok = completedSuccessfully.get()
                PhonePermissions.completeExecution(
                    requestId = lease.requestId,
                    succeeded = ok,
                    summary = if (ok) "$tool 执行完成" else "",
                    error = if (ok) null else "文件操作已结束或被撤销",
                )
            }
            pending.values.filter { it.execution?.grant === this && it.job !== except }.forEach { it.job.cancel() }
            if (::execution.isInitialized) {
                CoroutineScope(Dispatchers.IO).launch { execution.dispose() }
            }
        }
    }

    fun close(
        notifyTurnEnded: Boolean = true,
        keepWeeklyRequests: Boolean = false,
    ) {
        supervisor.cancel()
        if (!keepWeeklyRequests) pending.values.forEach { it.job.cancel() }
        grants.values.toList().forEach { it.revoke() }
        if (notifyTurnEnded) onComputerTurnEnded?.invoke(null, null, bridgeId)
    }

    fun detach(
        sid: String,
        completedScope: PhoneCallScope? = null,
        notifyComputerTurnEnded: Boolean = true,
    ) {
        pending.values
            .filter { it.session == sid && (completedScope == null || it.pluginOwner == null || it.pluginOwner == completedScope) }
            .forEach { it.job.cancel() }
        grants.values.filter { it.owner.session == sid }.forEach { it.revoke() }
        if (notifyComputerTurnEnded) onComputerTurnEnded?.invoke(sid, completedScope, bridgeId)
    }

    fun withdraw(
        sid: String,
        id: String,
        plugin: Boolean? = null,
        method: String? = null,
    ) {
        pending[id]
            ?.takeIf {
                it.session == sid &&
                    (plugin == null || (it.pluginOwner != null) == plugin) &&
                    (method == null || it.method == method)
            }?.let {
                it.execution?.grant?.revoke()
                it.job.cancel()
            }
        if (plugin != true && (method == null || method == "device.authorize")) {
            grants.values.firstOrNull { it.requestId == id && it.owner.session == sid }?.revoke()
        }
    }

    // Socket frames are received in order. Apply withdrawals here, before an
    // IO worker can overtake a queued action. This only removes permission.
    // The full checks (including device bridge allowlist & profile status) still guard
    // every execution and reply, outside the socket lock.
    private fun control(
        method: String,
        owner: PhoneCallScope,
        params: JSONObject,
    ): JSONObject? =
        when (method) {
            "device.cancel" -> {
                val id = (params.opt("exec_id") as? String)?.takeIf { it.length in 1..64 }
                if (id != null) cancelled.add(owner to id)
                val execution =
                    pending.values.firstNotNullOfOrNull {
                        it.execution?.takeIf { op -> op.id == id && op.grant.owner == owner }
                    }
                execution?.grant?.revoke()
                JSONObject().put("cancelled", execution != null)
            }
            "device.release" -> {
                val grant = grants[params.optString("grant")]?.takeIf { it.owner == owner }
                grant?.revoke()
                JSONObject().put("released", grant != null)
            }
            else -> null
        }

    fun receive(frame: JSONObject) {
        val id = deviceRequestId(frame) ?: return
        val method = frame.opt("method") as? String ?: return
        val receivedAt = if (method == "device.exec") clock() else 0L
        val params = frame.optJSONObject("params")
        if (params == null || params.opt("device_id") != device) return error(id, 4404)
        val sid =
            (params.opt("session_id") as? String)?.takeIf { it.isNotBlank() }
                ?: return error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
        if (seen.size >= 32768 || !seen.add(id)) return error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
        if (!deviceBridgeEnabled) return error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
        if (pending.size >= 24 && method !in setOf("device.cancel", "device.release")) {
            return error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
        }
        val ticket = generation.get()
        if (!phoneLock.unlocked()) {
            locked()
            return error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
        }
        // Capture the authenticated turn at receipt. A delayed worker must never
        // join a replacement turn merely because the session id stayed the same.
        val owner = scope(sid) ?: return error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
        if (!protocol.addressedTo(profile, params.opt("profile"))) {
            return error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
        }
        val control = control(method, owner, params)
        val execution =
            if (method == "device.exec") {
                val grantKey = params.optString("grant")
                val grant =
                    grants[grantKey]?.takeIf { it.owner == owner && it.generation == ticket }
                if (grant == null) {
                    recordDiagnostic(PhoneBridgeDiagnosticEvent.GRANT_NOT_FOUND_OR_MISMATCH)
                    val revoked =
                        if (grants.containsKey(grantKey)) {
                            null
                        } else {
                            lookupRevokedReason(grantKey)?.takeIf { it.owner == owner }
                        }
                    return if (revoked?.reason == RevokeReason.EXPIRED) {
                        error(id, 4403, PHONE_OUTCOME_GRANT_EXPIRED_REASON, PHONE_OUTCOME_EXPIRED_CODE)
                    } else {
                        error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
                    }
                }
                val execId =
                    (params.opt("exec_id") as? String)?.takeIf { it.length in 1..64 }
                        ?: return error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
                if ((owner to execId) in cancelled || pending.values.any { it.execution?.id == execId }) {
                    return error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
                }
                // The native DeviceEnvironment sends a per-command timeout in 1..86400 seconds.
                // The independent grant and turn checks can always end it sooner.
                val deadline =
                    if (grant.tool == "computer_use") {
                        val seconds = params.nativeInteger("timeout_s")?.coerceIn(1L, 86_400L)?.toInt() ?: 90
                        PhoneComputerDeadline(seconds, clock, receivedAt)
                    } else {
                        null
                    }
                Execution(grant, execId, deadline)
            } else {
                null
            }
        val entered = AtomicBoolean()
        val enteredExec = AtomicBoolean(false)
        val job =
            tasks.launch(start = CoroutineStart.LAZY) {
                entered.set(true)
                try {
                    if (scope(sid) != owner || !protocol.accepts(profile, params.opt("profile")) || !live(ticket)) {
                        error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
                        return@launch
                    }
                    val result =
                        when {
                            control != null -> control
                            execution != null -> execute(execution, params, enteredExec)
                            method == "device.authorize" -> authorize(id, owner, params, ticket)
                            else -> return@launch error(id, -32601)
                        }
                    currentCoroutineContext().ensureActive()
                    if (!live(ticket)) throw SecurityException()
                    val token = execution?.grant?.key ?: result.opt("grant") as? String
                    // Use the same lock as stop, detach and incoming control frames.
                    // Never hand bytes from a retired execution to a replacement turn.
                    synchronized(replyLock) {
                        if (!phoneLock.unlocked()) locked()
                        val valid =
                            pending[id]?.job?.isActive == true &&
                                profileAccess.current &&
                                generation.get() == ticket &&
                                scope(sid) == owner &&
                                (token == null || grants[token]?.let { it.owner == owner && clock() < it.deadline } == true)
                        if (!valid) throw SecurityException()
                        send(envelope(id).put("result", result))
                    }
                } catch (_: CancellationException) {
                    if (enteredExec.get()) {
                        recordDiagnostic(PhoneBridgeDiagnosticEvent.OUTCOME_UNKNOWN)
                        if (supervisor.isActive) error(id, 4403, PHONE_OUTCOME_UNKNOWN_REASON, PHONE_OUTCOME_UNKNOWN_CODE)
                    } else if (supervisor.isActive) {
                        error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
                    }
                } catch (outcome: PhoneBridgeOutcomeException) {
                    if (enteredExec.get()) {
                        recordDiagnostic(PhoneBridgeDiagnosticEvent.OUTCOME_UNKNOWN)
                        error(id, 4403, PHONE_OUTCOME_UNKNOWN_REASON, PHONE_OUTCOME_UNKNOWN_CODE)
                    } else {
                        error(id, 4403, outcome.message, outcome.outcomeCode)
                    }
                } catch (_: SecurityException) {
                    if (enteredExec.get()) {
                        recordDiagnostic(PhoneBridgeDiagnosticEvent.OUTCOME_UNKNOWN)
                        error(id, 4403, PHONE_OUTCOME_UNKNOWN_REASON, PHONE_OUTCOME_UNKNOWN_CODE)
                    } else {
                        error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
                    }
                } catch (problem: FolderProblem) {
                    error(id, 4500, problem.reason)
                } catch (_: Exception) {
                    error(id, 4500)
                }
            }
        pending[id] = Pending(sid, job, ticket, execution, method = method)
        job.invokeOnCompletion {
            pending.remove(id)
            if (!entered.get() && supervisor.isActive) error(id, 4403, PHONE_OUTCOME_INVALID_REASON, PHONE_OUTCOME_INVALID_CODE)
        }
        job.start()
    }

    fun pendingPlugin(id: String): Job? = pending[id]?.takeIf { it.pluginOwner != null }?.job

    private class PluginPreDispatchAuthException(
        val code: String,
        override val message: String,
    ) : RuntimeException(message)

    /**
     * Local plugins share one server_requests path, independent of the device descriptor.
     * session_plugin_rpc.py preserves an explicit refusal inside a successful transport
     * envelope. A transport error alone can leave the outcome of a write unknown.
     */
    fun receivePluginRequest(frame: JSONObject) {
        val id = deviceRequestId(frame) ?: return
        if (pendingPlugin(id) != null) return
        val params = frame.optJSONObject("params") ?: return error(id, 4403)
        val plugin = params.phonePlugin() ?: return error(id, -32601)
        val weekly = plugin == PhonePlugin.WEEKLY_REMINDER
        val supported = if (weekly) weeklyReminder != null else calendarHandler != null
        if (!supported) return error(id, -32601)
        val sid = (params.opt("session_id") as? String)?.takeIf { it.isNotBlank() } ?: return error(id, 4403)
        if (seen.size >= 32768 || !seen.add(id)) return error(id, 4403)
        if (pending.size >= 24) return error(id, 4403)
        val ticket = generation.get()
        val owner = scope(sid) ?: return error(id, 4403)
        if (!frame.matchesPhonePluginScope(profile, sid)) return error(id, 4403)
        val payload = params.optJSONObject("payload") ?: return error(id, 4403)
        if (!weekly && payload.has("device_id") && payload.opt("device_id") != device) return error(id, 4404)
        // A regrant to the same device cannot authorize a request from the preceding grant.
        val captured = weeklyAccess
        val granted = if (weekly) captured != null else calendarEnabled
        if (!granted) return sendPluginAuthError(id, "authorization_revoked", plugin.revokedMessage)

        val requests = if (weekly) weeklyTasks else tasks

        fun currentOwner(): Boolean {
            val active = if (weekly) accountCurrent?.invoke() ?: current() else current()
            return active && scope(sid) == owner
        }

        // A confirmation can be cancelled or denied after the calendar bridge was replaced.
        fun reportFailure(frame: JSONObject) {
            synchronized(replyLock) {
                if (weekly && requests.isActive && profileAccess.current && currentOwner()) {
                    (sendCommittedCalendar ?: send)(frame)
                } else {
                    send(frame)
                }
            }
        }

        val entered = AtomicBoolean()
        val job =
            requests.launch(start = CoroutineStart.LAZY) {
                entered.set(true)
                try {
                    if (!requests.isActive || !profileAccess.current || !currentOwner()) {
                        sendPluginAuthError(id, "authorization_revoked", plugin.revokedMessage, ::reportFailure)
                        return@launch
                    }
                    val response =
                        if (weekly) {
                            val action = checkNotNull(weeklyReminder)
                            val original = checkNotNull(captured)
                            if (original.subject.botProfile != profile || action.access() != original) {
                                sendPluginAuthError(id, "authorization_revoked", plugin.revokedMessage, ::reportFailure)
                                return@launch
                            }
                            val task = currentCoroutineContext().job
                            // Only the action can distinguish revocation from its own ONCE consumption.
                            action.execute(original, owner, payload) {
                                !task.isActive || !requests.isActive || !profileAccess.current || !currentOwner()
                            }
                        } else {
                            executeCalendar(owner, payload)
                        }
                    val deliverAfterSelfConsume = response.committed || response.onceConsumedBySelf
                    if (!deliverAfterSelfConsume) {
                        currentCoroutineContext().ensureActive()
                        if (!requests.isActive || !profileAccess.current || !currentOwner()) throw SecurityException()
                        // A failed write may be indeterminate. Never replace that report with a refusal.
                        if (weekly && response.status in 200..299 && weeklyReminder?.access() != captured) {
                            sendPluginAuthError(id, "authorization_revoked", plugin.revokedMessage, ::reportFailure)
                            return@launch
                        }
                    }
                    val reply = JSONObject().put("ok", true).put("value", response.body)
                    synchronized(replyLock) {
                        val valid =
                            if (deliverAfterSelfConsume) {
                                (accountCurrent?.invoke() ?: current()) && scope(sid) == owner && (!weekly || profileAccess.current)
                            } else {
                                pending[id]?.job?.isActive == true && profileAccess.current && currentOwner()
                            }
                        if (!valid) throw SecurityException()
                        // Weekly replies, including outcome_unknown, belong to the socket and
                        // the verified turn above. Device/calendar grants may already have changed.
                        val sink = if (weekly || deliverAfterSelfConsume) (sendCommittedCalendar ?: send) else send
                        // A failed enqueue does not permit a second, contradictory reply.
                        try {
                            sink(envelope(id).put("result", reply))
                        } catch (_: Exception) {
                            return@launch
                        }
                    }
                } catch (authError: PluginPreDispatchAuthException) {
                    sendPluginAuthError(id, authError.code, authError.message, ::reportFailure)
                } catch (_: CancellationException) {
                    if (requests.isActive) error(id, 4403, sink = ::reportFailure)
                } catch (_: SecurityException) {
                    error(id, 4403, sink = ::reportFailure)
                } catch (_: Exception) {
                    error(id, 4500, "Could not complete the phone plugin request", sink = ::reportFailure)
                }
            }
        pending[id] = Pending(sid, job, ticket, null, method = "plugin.request", pluginOwner = owner)
        val revoke = if (weekly) profileAccess.onRevoked { job.cancel() } else null
        job.invokeOnCompletion {
            revoke?.dispose()
            pending.remove(id)
            if (!entered.get() && requests.isActive) {
                sendPluginAuthError(id, "cancelled", "Phone plugin request was cancelled before execution.", ::reportFailure)
            }
        }
        job.start()
    }

    private suspend fun executeCalendar(
        owner: PhoneCallScope,
        envelope: JSONObject,
    ): LocalCalendarResponse {
        val handler =
            calendarHandler
                ?: throw PluginPreDispatchAuthException("authorization_revoked", IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE)
        val subject =
            calendarSubject?.invoke()
                ?: throw PluginPreDispatchAuthException("authorization_revoked", IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE)
        if (subject.botProfile != profile) {
            throw PluginPreDispatchAuthException("authorization_revoked", "Calendar authorization does not match this Bot.")
        }
        val callId = (envelope.opt("call_id") as? String).orEmpty()
        val idempotencyKey = (envelope.opt("idempotency_key") as? String).orEmpty()
        val channel = (envelope.opt("channel") as? String).orEmpty()
        val requestJson = envelope.optJSONObject("request") ?: throw SecurityException()
        val ownership =
            LocalCalendarOwnership(
                subject = subject,
                sessionId = owner.session,
                taskId = owner.run.id,
                callId = callId,
                idempotencyKey = idempotencyKey,
                channel = channel,
                inForeground = inForegroundProvider(),
                screenUnlocked = phoneLock.unlocked(),
                turnEpoch = owner.epoch,
            )
        return handler(ownership, requestJson) {
            !calendarLive() || scope(owner.session) != owner
        }
    }

    private fun sendPluginAuthError(
        id: String,
        code: String,
        message: String,
        sink: (JSONObject) -> Unit = send,
    ) {
        val body = JSONObject().put("error", message).put("code", code)
        runCatching { sink(envelope(id).put("result", JSONObject().put("ok", true).put("value", body))) }
    }

    private fun authorizeDenied(
        code: String,
        reason: String,
    ): JSONObject = JSONObject().put("denied", true).put("code", code).put("reason", reason)

    private suspend fun authorize(
        requestId: String,
        owner: PhoneCallScope,
        p: JSONObject,
        ticket: Long,
    ): JSONObject {
        val tool = p.opt("tool") as? String ?: throw SecurityException()
        val callId = (p.opt("tool_call_id") as? String).orEmpty()
        val summary = p.opt("summary") as? String ?: throw SecurityException()
        val detail = (p.opt("detail") as? String).orEmpty()
        val denied = authorizeDenied(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, PHONE_OUTCOME_EXPLICIT_DENIED_REASON)
        val invalid = authorizeDenied(PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
        val approvalTimedOut = authorizeDenied(PHONE_OUTCOME_EXPIRED_CODE, PHONE_OUTCOME_APPROVAL_TIMEOUT_REASON)
        val expiredGrant = authorizeDenied(PHONE_OUTCOME_EXPIRED_CODE, PHONE_OUTCOME_GRANT_EXPIRED_REASON)
        if (callId.length > 200) return invalid
        if (grants.size >= 8) {
            recordDiagnostic(PhoneBridgeDiagnosticEvent.GRANT_LIMIT_EXCEEDED)
            return invalid
        }
        if (callId.isNotBlank() && !started.add(phoneTextDigest("$owner\u0000$callId"))) {
            recordDiagnostic(PhoneBridgeDiagnosticEvent.CALL_ID_REPLAY)
            return invalid
        }
        val grant =
            Grant(
                owner = owner,
                requestId = requestId,
                callId = callId,
                tool = tool,
                generation = ticket,
                ttlMs = if (tool == "computer_use") COMPUTER_USE_GRANT_TTL_MS else GRANT_TTL_MS,
            )
        if (tool == "computer_use") {
            if (callId.isBlank()) return invalid
            val parsed = computer?.invoke(owner, detail, grant::valid) ?: return denied
            when (parsed) {
                is PhoneComputerParseResult.Ready -> grant.execution = parsed.execution
                is PhoneComputerParseResult.Rejected -> {
                    if (parsed.code == PHONE_OUTCOME_INVALID_CODE) {
                        if (!live(ticket)) throw SecurityException()
                        throw PhoneBridgeOutcomeException(parsed.code, parsed.reason)
                    }
                    return authorizeDenied(parsed.code, parsed.reason)
                }
            }
        } else {
            val request = PhoneFileRequest.parse(tool, summary, detail, canWrite) ?: return denied
            if (authorizeLease != null) {
                var leaseCallFinished = false
                val lease =
                    withTimeoutOrNull(AUTHORIZE_WAIT_TIMEOUT_MS) {
                        authorizeLease
                            .invoke(owner, requestId, request, grant.deadline) {
                                grant.revoke()
                            }.also { leaseCallFinished = true }
                    }
                if (!leaseCallFinished) return approvalTimedOut
                if (lease == null) return invalid
                if (!lease.allowed) {
                    val code = lease.denialCode ?: PHONE_OUTCOME_EXPLICIT_DENIED_CODE
                    val reason = lease.denialReason ?: PHONE_OUTCOME_EXPLICIT_DENIED_REASON
                    return authorizeDenied(code, reason)
                }
                grant.fileLease = lease
                if (currentCoroutineContext()[Job]?.isActive != true ||
                    !live(ticket) ||
                    scope(owner.session) != owner ||
                    clock() >= grant.deadline ||
                    !lease.isStillValid()
                ) {
                    val expired = clock() >= grant.deadline
                    grant.fileLease = null
                    PhonePermissions.completeExecution(lease.requestId, succeeded = false, error = "文件授权窗口已失效")
                    return if (expired) expiredGrant else invalid
                }
            } else {
                var approveFinished = false
                val approved =
                    withTimeoutOrNull(AUTHORIZE_WAIT_TIMEOUT_MS) {
                        approve(request, grant.deadline).also { approveFinished = true }
                    }
                if (!approveFinished) return approvalTimedOut
                if (approved != true) return denied
                currentCoroutineContext().ensureActive()
                if (!live(ticket) || scope(owner.session) != owner) return invalid
                if (clock() >= grant.deadline) return expiredGrant
            }
            grant.execution =
                createExecution?.invoke(owner, request, grant.deadline, grant::valid) { grant.revoke() }
                    ?: create(request, grant.deadline, grant::valid)
        }
        grants[grant.key] = grant
        if (currentCoroutineContext()[Job]?.isActive != true || !grant.valid()) {
            val expired = clock() >= grant.deadline
            grant.revoke(reason = if (expired) RevokeReason.EXPIRED else RevokeReason.INVALID_OR_UNAVAILABLE)
            return if (expired) expiredGrant else invalid
        }
        val remaining = grant.deadline - clock()
        if (remaining < 1000L) {
            grant.revoke(reason = RevokeReason.EXPIRED)
            return expiredGrant
        }
        tasks.launch {
            delay(remaining)
            if (grants[grant.key] === grant) {
                recordDiagnostic(PhoneBridgeDiagnosticEvent.GRANT_TTL_REVOKED)
                grant.revoke(reason = RevokeReason.EXPIRED)
            }
        }
        return JSONObject().put("grant", grant.key).put("scope", "once").put("expires_in_s", remaining / 1000L)
    }

    private suspend fun execute(
        operation: Execution,
        p: JSONObject,
        enteredExec: AtomicBoolean,
    ): JSONObject {
        val grant = operation.grant
        val owner = grant.owner
        val id = operation.id
        val command = p.opt("command") as? String ?: throw SecurityException()
        val input = p.opt("stdin") as? String
        val cwd = p.opt("cwd") as? String
        if (grant.executions.size >= 128 || !grant.executions.add(id)) throw SecurityException()
        try {
            currentCoroutineContext().ensureActive()
            val grantValid = grant.valid()
            if (!grantValid || (owner to id) in cancelled) {
                if (!grantValid) {
                    recordDiagnostic(PhoneBridgeDiagnosticEvent.GRANT_INVALID_AT_EXEC)
                    if (clock() >= grant.deadline) {
                        throw PhoneBridgeOutcomeException(PHONE_OUTCOME_EXPIRED_CODE, PHONE_OUTCOME_GRANT_EXPIRED_REASON)
                    }
                }
                throw PhoneBridgeOutcomeException(PHONE_OUTCOME_INVALID_CODE, PHONE_OUTCOME_INVALID_REASON)
            }
            val end = grant.callId.takeIf(String::isNotBlank)?.let { onPhone(owner, it, grant.tool) }
            var completed = false
            try {
                enteredExec.set(true)
                val deadline = operation.commandDeadline
                val result =
                    if (deadline != null) {
                        withContext(deadline) { grant.execution.execute(command, cwd, input, deadline.seconds) }
                    } else {
                        val seconds = p.nativeInteger("timeout_s")?.coerceIn(1L, 90L)?.toInt() ?: 90
                        grant.execution.execute(command, cwd, input, seconds)
                    }
                currentCoroutineContext().ensureActive()
                if (!grant.valid()) {
                    recordDiagnostic(PhoneBridgeDiagnosticEvent.GRANT_INVALID_AT_EXEC)
                    throw SecurityException()
                }
                completed = true
                grant.completedSuccessfully.set(true)
                return result
            } finally {
                end?.invoke(completed)
            }
        } catch (e: Throwable) {
            grant.completedSuccessfully.set(false)
            val expired = !enteredExec.get() && clock() >= grant.deadline
            grant.revoke(
                currentCoroutineContext()[Job],
                if (expired) RevokeReason.EXPIRED else RevokeReason.INVALID_OR_UNAVAILABLE,
            )
            throw e
        }
    }

    private fun error(
        id: String,
        code: Int,
        why: String? = null,
        outcomeCode: String? = null,
        sink: (JSONObject) -> Unit = send,
    ) {
        val message =
            why ?: when (code) {
                4403 -> "Phone access denied"
                4404 -> "Not this device"
                -32601 -> "Method not found"
                else -> "Could not complete the operation in the phone folder"
            }
        val err = JSONObject().put("code", code).put("message", message)
        if (outcomeCode != null) {
            err.put("data", JSONObject().put("code", outcomeCode).put("reason", message))
        }
        sink(envelope(id).put("error", err))
    }

    private fun envelope(id: String) = JSONObject().put("jsonrpc", "2.0").put("id", id)

    companion object {
        private val nextBridgeId = AtomicLong(0L)

        fun nextId(): Long = nextBridgeId.incrementAndGet()
    }
}

internal fun deviceRequestId(frame: JSONObject) =
    (frame.opt("id") as? String)?.takeIf {
        it.startsWith("srq-") && it.length in 5..96 && it.all { c -> c.isLetterOrDigit() || c == '_' || c == '-' }
    }
