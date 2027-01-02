package app.hermes.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private const val GRANT_STORE_SCHEMA_VERSION = 2
private const val GRANT_STORE_PREF_FEATURE = "mobile_grant_policy_v2"
private const val GRANT_STORE_PAYLOAD_KEY = "payload"
private const val GRANT_STORE_META_NAMESPACE = "__meta_global_revocation__"
private const val GRANT_STORE_GLOBAL_REVOKE_KEY = "revoke_all_generation"
private const val GRANT_STORE_GLOBAL_NONCE_KEY = "revoke_all_nonce"

private data class GlobalRevocationState(
    val generation: Long,
    val nonce: String,
)

internal interface MobileGrantStorage {
    fun read(namespace: String): String?

    fun write(
        namespace: String,
        payload: String,
    ): Boolean

    fun remove(namespace: String): Boolean

    fun namespaces(): Set<String>
}

internal class InMemoryMobileGrantStorage : MobileGrantStorage {
    private val map = ConcurrentHashMap<String, String>()

    override fun read(namespace: String): String? = map[namespace]

    override fun write(
        namespace: String,
        payload: String,
    ): Boolean {
        map[namespace] = payload
        return true
    }

    override fun remove(namespace: String): Boolean {
        map.remove(namespace)
        return true
    }

    override fun namespaces(): Set<String> = map.keys.filterNot { it == GRANT_STORE_META_NAMESPACE }.toSet()
}

internal class SharedPreferencesMobileGrantStorage(
    context: Context,
) : MobileGrantStorage {
    private val app = context.applicationContext
    private val indexPrefs = app.getSharedPreferences("${GRANT_STORE_PREF_FEATURE}_index", Context.MODE_PRIVATE)

    override fun read(namespace: String): String? =
        app.accountPreferences(GRANT_STORE_PREF_FEATURE, namespace).getString(GRANT_STORE_PAYLOAD_KEY, null)

    override fun write(
        namespace: String,
        payload: String,
    ): Boolean {
        val prefs = app.accountPreferences(GRANT_STORE_PREF_FEATURE, namespace)
        // Publish the index first. A failed record write may leave an empty key, never an undiscoverable grant.
        if (namespace != GRANT_STORE_META_NAMESPACE &&
            !indexPrefs.contains(namespace) &&
            !indexPrefs.commitOrRestore(mapOf(namespace to true))
        ) {
            return false
        }
        return prefs.commitOrRestore(mapOf(GRANT_STORE_PAYLOAD_KEY to payload))
    }

    override fun remove(namespace: String): Boolean {
        val prefs = app.accountPreferences(GRANT_STORE_PREF_FEATURE, namespace)
        val cleared = prefs.commitOrRestore(mapOf(GRANT_STORE_PAYLOAD_KEY to null))
        indexPrefs.commitOrRestore(mapOf(namespace to null))
        return cleared
    }

    override fun namespaces(): Set<String> =
        indexPrefs.all.keys
            .filterNot { it == GRANT_STORE_META_NAMESPACE }
            .toSet()
}

/** Represents legacy v1 5-minute window / calendar_registration / folder state for one-way migration. */
internal data class LegacyMobileWindowState(
    val registrationState: String?,
    val legacyGrant: MobileActionGrant? = null,
    val acceptedAtWallMs: Long? = null,
    val expiresAtWallMs: Long? = null,
    val calendarId: String? = null,
    val includeLocation: Boolean = false,
    val readCalendarId: String? = null,
)

internal data class LegacyMigrationResult(
    val alreadyMigrated: Boolean,
    val migratedGrants: List<MobileCapabilityGrant>,
    val requiresReauthorization: Boolean,
    val generationBumped: Boolean,
)

internal data class LegacyFolderMigrationResult(
    val alreadyMigrated: Boolean,
    val grant: MobileCapabilityGrant?,
)

internal class UnreadableMobileGrantStoreException(
    val subject: MobileGrantSubject,
) : IllegalStateException("手机授权记录已损坏，无法读取或更新，请手动重置并重新配对")

internal class GrantTransferChanged : IllegalStateException()

internal data class GrantTransferGeneration(
    val global: String,
    val subject: Long,
    val capability: Long,
)

/** Only inspect these snapshots and guard independent storage. Never call the grant store from prepare. */
internal class GrantTransfer(
    val source: MobileGrantSubject,
    val expected: Map<String, GrantTransferGeneration>,
    val prepare: (List<MobileCapabilityGrant>, MobileCapabilityGrant) -> Boolean,
)

private data class SubjectGrantRecord(
    val subjectGeneration: Long = 0L,
    val retired: Boolean = false,
    val capabilityGenerations: Map<MobileCapability, Long> = emptyMap(),
    val migratedFromV1: Boolean = false,
    val migratedFolderKeys: Set<String> = emptySet(),
    val revokedRequestTombstones: Map<String, Long> = emptyMap(),
    val grants: List<MobileCapabilityGrant> = emptyList(),
    val unreadable: Boolean = false,
)

/**
 * Persists scoped capability grants isolated strictly per MobileGrantSubject (server, account, device, bot).
 * Tracks both subject-wide and per-capability revocation generations plus persisted 48h revoked-request tombstones.
 * Malformed payloads fail closed without granting permissions.
 */
internal class MobileGrantStore(
    private val storage: MobileGrantStorage,
    private val clockWallMs: () -> Long = System::currentTimeMillis,
) {
    internal val runtime = MobileGrantRuntime.forStorage(storage)
    private val lock = runtime
    private val listeners = runtime.listeners

    fun addListener(listener: (MobileGrantSubject?) -> Unit): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    internal fun notifyChanged(subject: MobileGrantSubject?) {
        listeners.forEach { runCatching { it(subject) } }
    }

    private fun loadGlobalRevocationState(): GlobalRevocationState? {
        val raw = storage.read(GRANT_STORE_META_NAMESPACE) ?: return GlobalRevocationState(0L, "")
        return runCatching {
            val parsed = JSONObject(raw)
            val genValue = parsed.opt(GRANT_STORE_GLOBAL_REVOKE_KEY)
            val gen =
                when (genValue) {
                    is Long -> genValue
                    is Int -> genValue.toLong()
                    else -> return@runCatching null
                }
            val nonceRaw = if (parsed.has(GRANT_STORE_GLOBAL_NONCE_KEY)) parsed.opt(GRANT_STORE_GLOBAL_NONCE_KEY) else ""
            val nonce = nonceRaw as? String ?: return@runCatching null
            if (gen < 0L || (gen > 0L && nonce.isBlank())) null else GlobalRevocationState(gen, nonce)
        }.getOrNull()
    }

    private fun bumpGlobalRevokeAllGeneration(): Long {
        val next = (loadGlobalRevocationState()?.generation ?: 0L) + 1L
        val nonce = UUID.randomUUID().toString()
        val encoded =
            JSONObject()
                .put(GRANT_STORE_GLOBAL_REVOKE_KEY, next)
                .put(GRANT_STORE_GLOBAL_NONCE_KEY, nonce)
                .toString()
        check(storage.write(GRANT_STORE_META_NAMESPACE, encoded))
        return next
    }

    /**
     * Identify what the phone-control switch would replace across a paired and a local device.
     * Rechecking only the login misses revocation in another window, including revoke-all on an empty row.
     */
    internal fun phoneControlReviewKey(
        primary: MobileGrantSubject,
        devices: List<MobileGrantSubject>,
        stopped: (MobileCapabilityGrant) -> Boolean = { false },
    ): String? =
        synchronized(lock) {
            if (devices.firstOrNull()?.matches(primary) != true) return@synchronized null
            val globalRevocation = loadGlobalRevocationState() ?: return@synchronized null
            val state =
                JSONArray()
                    .put(primary.storageKey())
                    .put(globalRevocation.generation)
                    .put(globalRevocation.nonce)
            val capability = MobileCapability.DEVICE_EXECUTION
            val now = clockWallMs()
            for ((key, device) in devices.associateBy { it.storageKey() }.toSortedMap()) {
                if (device.normalizedOrigin != primary.normalizedOrigin ||
                    device.accountIdentity != primary.accountIdentity ||
                    device.botProfile != primary.botProfile
                ) {
                    return@synchronized null
                }
                val record = loadRecord(device)
                val retired = record.retired || key in runtime.blocked
                if (retired && device.matches(primary)) return@synchronized null
                val active =
                    record.grants
                        .filter { it.capability == capability && it.isActiveAt(now) }
                        .sortedBy { it.grantId }
                        .map { JSONArray().put(it.grantId).put(stopped(it)) }
                state
                    .put(key)
                    .put(retired)
                    .put(record.subjectGeneration)
                    .put(record.capabilityGenerations[capability] ?: 0L)
                    .put(JSONArray(active))
            }
            phoneTextDigest(state.toString())
        }

    fun sessionEpochFor(subject: MobileGrantSubject): Long = runtime.stopEpochs[subject.storageKey()]?.get() ?: 0L

    fun bumpSessionEpoch(subject: MobileGrantSubject): Long =
        runtime.stopEpochs.computeIfAbsent(subject.storageKey()) { AtomicLong(0L) }.incrementAndGet()

    fun activeSessionScopeCap(subject: MobileGrantSubject): MobileSessionScopeCap? = runtime.sessionCaps[subject.storageKey()]

    internal fun activateSessionScopeCap(
        subject: MobileGrantSubject,
        cap: MobileSessionScopeCap,
    ): MobileSessionScopeCap {
        val generation = runtime.nextCapGeneration.incrementAndGet()
        val active = cap.copy(generation = generation)
        runtime.sessionCaps[subject.storageKey()] = active
        bumpSessionEpoch(subject)
        notifyChanged(subject)
        return active
    }

    internal fun clearSessionScopeCap(
        subject: MobileGrantSubject,
        expectedGeneration: Long,
    ): Boolean {
        val key = subject.storageKey()
        val existing = runtime.sessionCaps[key] ?: return false
        if (existing.generation != expectedGeneration) return false
        val removed = runtime.sessionCaps.remove(key, existing)
        if (removed) {
            bumpSessionEpoch(subject)
            notifyChanged(subject)
        }
        return removed
    }

    /** One consistent read before a claim. The response may cover several unrelated capabilities. */
    internal fun claimGrants(
        subject: MobileGrantSubject,
        nowWallMs: Long,
    ): MobileClaimGrants =
        synchronized(lock) {
            val record = loadRecord(subject)
            val active =
                record.grants
                    .filter { it.subject.matches(subject) && it.isActiveAt(nowWallMs) }
                    .groupBy({ it.capability }, { it.grantId })
            MobileClaimGrants(
                record.subjectGeneration,
                record.capabilityGenerations,
                active,
                !record.retired && !record.unreadable && subject.storageKey() !in runtime.blocked,
            )
        }

    fun subjectGenerationFor(subject: MobileGrantSubject): Long =
        synchronized(lock) {
            loadRecord(subject).subjectGeneration
        }

    private fun SubjectGrantRecord.transferGeneration(capability: MobileCapability): GrantTransferGeneration? =
        loadGlobalRevocationState()?.let {
            GrantTransferGeneration(it.nonce, subjectGeneration, capabilityGenerations[capability] ?: 0L)
        }

    internal fun transferGeneration(
        subject: MobileGrantSubject,
        capability: MobileCapability,
    ): GrantTransferGeneration? = synchronized(lock) { loadRecord(subject).transferGeneration(capability) }

    fun capabilityGenerationFor(
        subject: MobileGrantSubject,
        capability: MobileCapability,
    ): Long =
        synchronized(lock) {
            loadRecord(subject).capabilityGenerations[capability] ?: 0L
        }

    /** Backwards-compatible alias for subject-wide generation checks. */
    fun generationFor(subject: MobileGrantSubject): Long = subjectGenerationFor(subject)

    fun bumpCapabilityGeneration(
        subject: MobileGrantSubject,
        capability: MobileCapability,
    ): Long {
        val next =
            synchronized(lock) {
                val record = loadRecord(subject)
                if (record.unreadable) {
                    runtime.blocked.add(subject.storageKey())
                    throw UnreadableMobileGrantStoreException(subject)
                }
                val updatedMap = record.capabilityGenerations.toMutableMap()
                val nextGen = (updatedMap[capability] ?: 0L) + 1L
                updatedMap[capability] = nextGen
                saveRecord(subject, record.copy(capabilityGenerations = updatedMap))
                nextGen
            }
        notifyChanged(subject)
        return next
    }

    fun recordRevokedRequests(
        subject: MobileGrantSubject,
        requestIds: Collection<String>,
        nowWallMs: Long = clockWallMs(),
    ) {
        if (requestIds.isEmpty()) return
        synchronized(lock) {
            val record = loadRecord(subject)
            if (record.unreadable) {
                runtime.blocked.add(subject.storageKey())
                throw UnreadableMobileGrantStoreException(subject)
            }
            val pruned =
                mergeRevokedTombstones(record.revokedRequestTombstones, requestIds, nowWallMs)
            saveRecord(subject, record.copy(revokedRequestTombstones = pruned))
        }
    }

    private fun mergeRevokedTombstones(
        existing: Map<String, Long>,
        requestIds: Collection<String>,
        nowWallMs: Long,
    ): Map<String, Long> {
        val pruned =
            existing
                .filterValues { nowWallMs - it <= REVOKED_REQUEST_TOMBSTONE_TTL_MS }
                .toMutableMap()
        for (id in requestIds) {
            if (id.isNotBlank()) pruned[id] = nowWallMs
        }
        return if (pruned.size > MAX_REVOKED_REQUEST_TOMBSTONES) {
            pruned.entries
                .sortedByDescending { it.value }
                .take(MAX_REVOKED_REQUEST_TOMBSTONES)
                .associate { it.key to it.value }
        } else {
            pruned
        }
    }

    fun isRequestRevoked(
        subject: MobileGrantSubject,
        requestId: String,
        nowWallMs: Long = clockWallMs(),
    ): Boolean =
        synchronized(lock) {
            val ts = loadRecord(subject).revokedRequestTombstones[requestId] ?: return@synchronized false
            nowWallMs - ts <= REVOKED_REQUEST_TOMBSTONE_TTL_MS
        }

    fun upsert(
        grant: MobileCapabilityGrant,
        expectedGeneration: Long? = null,
        transfer: GrantTransfer? = null,
        notify: Boolean = true,
    ): MobileCapabilityGrant {
        val saved =
            synchronized(lock) {
                val record = loadRecord(grant.subject)
                if (transfer != null &&
                    (record.retired || grant.subject.storageKey() in runtime.blocked || record.grants.any { it.grantId == grant.grantId })
                ) {
                    throw GrantTransferChanged()
                }
                check(
                    !record.retired &&
                        grant.subject.storageKey() !in runtime.blocked &&
                        (expectedGeneration == null || record.subjectGeneration == expectedGeneration),
                ) {
                    "原授权已失效，请重新配对"
                }
                val existing = record.grants.firstOrNull { it.grantId == grant.grantId }
                require(existing?.isRevoked != true) {
                    "Cannot resurrect revoked grantId ${grant.grantId}; create a new grant instead"
                }
                val capGens = record.capabilityGenerations.toMutableMap()
                val currentCapGen = capGens[grant.capability] ?: 0L
                val tightened =
                    grant.duration == MobileGrantDuration.DENY ||
                        (existing != null && existing != grant)
                val effectiveCapGen =
                    if (tightened) {
                        (currentCapGen + 1L).also { capGens[grant.capability] = it }
                    } else {
                        currentCapGen
                    }
                val normalized = grant.copy(revocationGeneration = effectiveCapGen)
                if (transfer != null) {
                    val same = transfer.source.matches(grant.subject)
                    val source = if (same) record else loadRecord(transfer.source)
                    if (source.retired || transfer.source.storageKey() in runtime.blocked) throw GrantTransferChanged()
                    if (transfer.expected[transfer.source.storageKey()] != source.transferGeneration(grant.capability) ||
                        transfer.expected[grant.subject.storageKey()] != record.transferGeneration(grant.capability)
                    ) {
                        throw GrantTransferChanged()
                    }
                    val current = if (same) record.grants else record.grants + source.grants
                    if (!transfer.prepare(current, normalized)) throw GrantTransferChanged()
                }
                val nextGrants = record.grants.filterNot { it.grantId == normalized.grantId } + normalized
                saveRecord(
                    grant.subject,
                    record.copy(
                        capabilityGenerations = capGens,
                        grants = nextGrants,
                    ),
                )
                normalized
            }
        if (notify) notifyChanged(grant.subject)
        return saved
    }

    fun grantsFor(
        subject: MobileGrantSubject,
        includeInactive: Boolean = false,
        nowWallMs: Long = clockWallMs(),
    ): List<MobileCapabilityGrant> =
        synchronized(lock) {
            val record = loadRecord(subject)
            if (!includeInactive && (record.retired || subject.storageKey() in runtime.blocked)) return@synchronized emptyList()
            val all = record.grants.filter { it.subject.matches(subject) }
            if (includeInactive) all else all.filter { it.isActiveAt(nowWallMs) }
        }

    fun activeGrantsFor(
        subject: MobileGrantSubject,
        nowWallMs: Long = clockWallMs(),
    ): List<MobileCapabilityGrant> = grantsFor(subject, includeInactive = false, nowWallMs = nowWallMs)

    fun grantById(
        subject: MobileGrantSubject,
        grantId: String,
    ): MobileCapabilityGrant? =
        synchronized(lock) {
            loadRecord(subject).grants.firstOrNull { it.grantId == grantId && it.subject.matches(subject) }
        }

    /** True ONLY if this grant exists, is not revoked/consumed/expired, and is NOT a DENY grant. */
    fun isGrantStillActive(
        subject: MobileGrantSubject,
        grantId: String,
        nowWallMs: Long = clockWallMs(),
        localCalendarHandlerEnabled: Boolean = false,
    ): Boolean = !isRetired(subject) && grantById(subject, grantId)?.isPermittingAt(nowWallMs, localCalendarHandlerEnabled) == true

    fun consumeOnceGrant(
        subject: MobileGrantSubject,
        grantId: String,
        nowWallMs: Long = clockWallMs(),
        onConsumedBeforeNotify: () -> Unit = {},
        localCalendarHandlerEnabled: Boolean = false,
    ): Boolean {
        val consumed =
            synchronized(lock) {
                val record = loadRecord(subject)
                if (record.retired || subject.storageKey() in runtime.blocked) return@synchronized false
                val target =
                    record.grants.firstOrNull { it.grantId == grantId && it.subject.matches(subject) }
                        ?: return@synchronized false
                if (target.duration != MobileGrantDuration.ONCE ||
                    !target.isPermittingAt(nowWallMs, localCalendarHandlerEnabled)
                ) {
                    return@synchronized false
                }
                val updated =
                    record.grants.map {
                        if (it.grantId == grantId) it.copy(consumedAtWallMs = nowWallMs) else it
                    }
                saveRecord(subject, record.copy(grants = updated))
                true
            }
        if (consumed) {
            onConsumedBeforeNotify()
            notifyChanged(subject)
        }
        return consumed
    }

    fun revokeGrant(
        subject: MobileGrantSubject,
        grantId: String,
        nowWallMs: Long = clockWallMs(),
        expected: MobileCapabilityGrant? = null,
        notify: Boolean = true,
    ): Long {
        var clearedLocation = false
        var changed = true
        val nextGeneration =
            try {
                synchronized(lock) {
                    val record = loadRecord(subject)
                    if (record.unreadable) {
                        clearedLocation = true
                        runtime.blocked.add(subject.storageKey())
                        throw UnreadableMobileGrantStoreException(subject)
                    }
                    val target = record.grants.firstOrNull { it.grantId == grantId }
                    if (expected != null && expected != target) {
                        changed = false
                        throw GrantTransferChanged()
                    }
                    clearedLocation = target?.capability == MobileCapability.LOCATION
                    val capGens = record.capabilityGenerations.toMutableMap()
                    val nextGen =
                        if (target != null) {
                            ((capGens[target.capability] ?: 0L) + 1L).also { capGens[target.capability] = it }
                        } else {
                            record.subjectGeneration
                        }
                    val updated =
                        record.grants.map { grant ->
                            if (grant.grantId == grantId && !grant.isRevoked) {
                                grant.copy(revokedAtWallMs = nowWallMs, revocationGeneration = nextGen)
                            } else {
                                grant
                            }
                        }
                    saveRecord(
                        subject,
                        record.copy(
                            capabilityGenerations = capGens,
                            grants = updated,
                        ),
                    )
                    nextGen
                }
            } finally {
                if (clearedLocation) clearPhoneCityCache()
                if (notify && changed) notifyChanged(subject)
            }
        return nextGeneration
    }

    fun revokeCapability(
        subject: MobileGrantSubject,
        capability: MobileCapability,
        nowWallMs: Long = clockWallMs(),
        notify: Boolean = true,
    ): Long {
        val nextGeneration =
            try {
                synchronized(lock) {
                    val record = loadRecord(subject)
                    if (record.unreadable) {
                        runtime.blocked.add(subject.storageKey())
                        throw UnreadableMobileGrantStoreException(subject)
                    }
                    val capGens = record.capabilityGenerations.toMutableMap()
                    val nextGen = (capGens[capability] ?: 0L) + 1L
                    capGens[capability] = nextGen
                    val updated =
                        record.grants.map { grant ->
                            if (grant.capability == capability && !grant.isRevoked) {
                                grant.copy(revokedAtWallMs = nowWallMs, revocationGeneration = nextGen)
                            } else {
                                grant
                            }
                        }
                    saveRecord(
                        subject,
                        record.copy(
                            capabilityGenerations = capGens,
                            grants = updated,
                        ),
                    )
                    nextGen
                }
            } finally {
                if (capability == MobileCapability.LOCATION) clearPhoneCityCache()
                if (notify) notifyChanged(subject)
            }
        return nextGeneration
    }

    fun revokeTask(
        subject: MobileGrantSubject,
        taskId: String,
        nowWallMs: Long = clockWallMs(),
        notify: Boolean = true,
    ): Set<String> {
        val revokedIds = linkedSetOf<String>()
        try {
            synchronized(lock) {
                val record = loadRecord(subject)
                if (record.unreadable) {
                    runtime.blocked.add(subject.storageKey())
                    throw UnreadableMobileGrantStoreException(subject)
                }
                val capGens = record.capabilityGenerations.toMutableMap()
                val affectedCaps =
                    record.grants
                        .filter { it.duration == MobileGrantDuration.DURING_TASK && it.boundTaskId == taskId && !it.isRevoked }
                        .mapTo(linkedSetOf()) { it.capability }
                for (cap in affectedCaps) {
                    capGens[cap] = (capGens[cap] ?: 0L) + 1L
                }
                val updated =
                    record.grants.map { grant ->
                        if (grant.duration == MobileGrantDuration.DURING_TASK &&
                            grant.boundTaskId == taskId &&
                            !grant.isRevoked
                        ) {
                            revokedIds.add(grant.grantId)
                            grant.copy(
                                revokedAtWallMs = nowWallMs,
                                revocationGeneration = capGens[grant.capability] ?: 0L,
                            )
                        } else {
                            grant
                        }
                    }
                saveRecord(
                    subject,
                    record.copy(
                        capabilityGenerations = capGens,
                        grants = updated,
                    ),
                )
            }
        } finally {
            if (notify) notifyChanged(subject)
        }
        return revokedIds
    }

    /** Enumerate subjects only from matching namespaces. Device ids can survive process death or key rotation. */
    internal fun registeredSubjects(): Set<MobileGrantSubject> =
        synchronized(lock) {
            buildSet {
                storage.namespaces().forEach { key ->
                    val record = decodeRecord(storage.read(key))
                    if (!record.retired) {
                        record.grants.forEach { grant ->
                            if (!grant.isRevoked && grant.subject.storageKey() == key) add(grant.subject)
                        }
                    }
                }
                runtime.active.values.forEach { add(it.subject) }
            }
        }

    internal fun isUnreadable(subject: MobileGrantSubject): Boolean =
        synchronized(lock) {
            loadRecord(subject).unreadable
        }

    internal fun isRetired(subject: MobileGrantSubject): Boolean =
        synchronized(lock) {
            subject.storageKey() in runtime.blocked || loadRecord(subject).retired
        }

    internal fun canResetCorruptedSubject(subject: MobileGrantSubject): Boolean =
        synchronized(lock) {
            val record = loadRecord(subject)
            record.unreadable || (record.retired && record.grants.isEmpty())
        }

    /**
     * Explicit user-confirmed reset strictly for a corrupted subject (or retrying a failed empty pairing
     * immediately after that reset). Writes an empty retired record with a bumped generation and preserved
     * revoked-request tombstones; clears unreadable/blocked only for this subject after the write succeeds.
     */
    internal fun resetCorruptedSubjectForEmptyPairing(
        subject: MobileGrantSubject,
        revokedRequestIds: Collection<String> = emptySet(),
        nowWallMs: Long = clockWallMs(),
    ): Long {
        val key = subject.storageKey()
        synchronized(lock) {
            val record = loadRecord(subject)
            val retryAfterEmptyReset = record.retired && record.grants.isEmpty()
            check(record.unreadable || retryAfterEmptyReset) {
                "仅允许重置已损坏的授权记录，不会重置健康授权"
            }
        }
        val nextGeneration =
            try {
                synchronized(lock) {
                    val record = loadRecord(subject)
                    val retryAfterEmptyReset = record.retired && record.grants.isEmpty()
                    check(record.unreadable || retryAfterEmptyReset) {
                        "仅允许重置已损坏的授权记录，不会重置健康授权"
                    }
                    runtime.blocked.add(key)
                    val baseGen = maxOf(record.subjectGeneration, runtime.lastSubjectGenerations[key] ?: 0L)
                    val nextGen = baseGen + 1L
                    val tombstones = mergeRevokedTombstones(record.revokedRequestTombstones, revokedRequestIds, nowWallMs)
                    val resetRecord =
                        SubjectGrantRecord(
                            subjectGeneration = nextGen,
                            retired = true,
                            capabilityGenerations = record.capabilityGenerations.mapValues { (_, gen) -> gen + 1L },
                            migratedFromV1 = true,
                            migratedFolderKeys = emptySet(),
                            revokedRequestTombstones = tombstones,
                            grants = emptyList(),
                            unreadable = false,
                        )
                    saveRecord(subject, resetRecord)
                    runtime.sessionCaps.remove(key)
                    runtime.blocked.remove(key)
                    nextGen
                }
            } finally {
                bumpSessionEpoch(subject)
                clearPhoneCityCache()
                notifyChanged(subject)
            }
        return nextGeneration
    }

    /** Registration may clear a local retirement only after an explicit, verified empty registration. */
    internal fun pairedEmpty(
        subject: MobileGrantSubject,
        originalGeneration: Long,
    ) {
        synchronized(lock) {
            val record = loadRecord(subject)
            check(!record.unreadable && record.subjectGeneration == originalGeneration && subject.storageKey() !in runtime.blocked)
            if (!record.retired) return
            check(record.grants.none { !it.isRevoked })
            saveRecord(
                subject,
                record.copy(
                    retired = false,
                    subjectGeneration = originalGeneration + 1,
                    grants = emptyList(),
                ),
            )
            synchronized(runtime.ledgerLock) {
                runtime.ledgerEntries.removeAll { it.subject.matches(subject) }
                runtime.ledger.value = runtime.ledgerEntries.toList().reversed()
            }
        }
        notifyChanged(subject)
    }

    internal fun retire(
        subject: MobileGrantSubject,
        nowWallMs: Long = clockWallMs(),
    ) {
        val key = subject.storageKey()
        try {
            synchronized(lock) {
                runtime.blocked.add(key)
                val record = loadRecord(subject)
                if (!record.unreadable) {
                    // Even a second retirement must invalidate an in-flight empty pairing receipt.
                    val generation = record.subjectGeneration + 1
                    saveRecord(
                        subject,
                        record.copy(
                            retired = true,
                            subjectGeneration = generation,
                            migratedFromV1 = true,
                            grants =
                                record.grants.map {
                                    if (it.isRevoked) it else it.copy(revokedAtWallMs = nowWallMs, revocationGeneration = generation)
                                },
                        ),
                    )
                    runtime.blocked.remove(key)
                }
            }
        } finally {
            bumpSessionEpoch(subject)
            clearPhoneCityCache()
            notifyChanged(subject)
        }
    }

    fun revokeSubject(
        subject: MobileGrantSubject,
        nowWallMs: Long = clockWallMs(),
        notify: Boolean = true,
    ): Long {
        val key = subject.storageKey()
        val nextGeneration =
            synchronized(lock) {
                val record = loadRecord(subject)
                val nextGen = maxOf(record.subjectGeneration, runtime.lastSubjectGenerations[key] ?: 0L) + 1L
                if (record.unreadable) {
                    runtime.blocked.add(key)
                } else {
                    val updated =
                        record.grants.map { grant ->
                            if (!grant.isRevoked) {
                                grant.copy(revokedAtWallMs = nowWallMs, revocationGeneration = nextGen)
                            } else {
                                grant
                            }
                        }
                    saveRecord(subject, record.copy(subjectGeneration = nextGen, grants = updated))
                }
                nextGen
            }
        bumpSessionEpoch(subject)
        clearPhoneCityCache()
        if (notify) notifyChanged(subject)
        return nextGeneration
    }

    fun revokeAll(
        nowWallMs: Long = clockWallMs(),
        notify: Boolean = true,
    ) {
        var firstFailure: Throwable? = null
        try {
            synchronized(lock) {
                runCatching { bumpGlobalRevokeAllGeneration() }.onFailure { if (firstFailure == null) firstFailure = it }
                for (namespace in storage.namespaces()) {
                    runCatching {
                        val record = decodeRecord(storage.read(namespace))
                        if (record.unreadable) return@runCatching
                        val nextGen = record.subjectGeneration + 1L
                        val updated =
                            record.grants.map { grant ->
                                if (!grant.isRevoked) {
                                    grant.copy(revokedAtWallMs = nowWallMs, revocationGeneration = nextGen)
                                } else {
                                    grant
                                }
                            }
                        val encoded = encodeRecord(record.copy(subjectGeneration = nextGen, grants = updated))
                        check(storage.write(namespace, encoded))
                    }.onFailure { if (firstFailure == null) firstFailure = it }
                }
            }
        } finally {
            runtime.stopEpochs.values.forEach { it.incrementAndGet() }
            runtime.sessionCaps.keys.forEach { key ->
                runtime.stopEpochs.computeIfAbsent(key) { AtomicLong(0L) }.incrementAndGet()
            }
            clearPhoneCityCache()
            if (notify) notifyChanged(null)
        }
        firstFailure?.let { throw it }
    }

    fun pruneInactive(
        subject: MobileGrantSubject,
        nowWallMs: Long = clockWallMs(),
    ) {
        synchronized(lock) {
            val record = loadRecord(subject)
            if (record.unreadable) return@synchronized
            val retained = record.grants.filter { it.isActiveAt(nowWallMs) }
            if (retained.size != record.grants.size) {
                saveRecord(subject, record.copy(grants = retained))
            }
        }
        notifyChanged(subject)
    }

    /**
     * Migrates legacy v1 5-minute foreground window or persistent busy/location state into v2 grants.
     * Rules:
     * 1. Runs once idempotently per subject; never revives grants user revoked after migration.
     * 2. NEVER silently escalates legacy ALWAYS_ASK permissions into AUTO_IN_SCOPE.
     * 3. Interrupted temporary / registration / withdrawing / withdrawn / expired 5-min windows do NOT auto-restore;
     *    instead they bump revocation generation and require explicit fresh authorization.
     * 4. Clamps clock skew (acceptedAtWallMs >= expiresAtWallMs) so migration never throws.
     */
    fun migrateLegacyWindowState(
        subject: MobileGrantSubject,
        legacy: LegacyMobileWindowState,
        nowWallMs: Long = clockWallMs(),
    ): LegacyMigrationResult {
        val result =
            synchronized(lock) {
                val record = loadRecord(subject)
                if (record.retired || subject.storageKey() in runtime.blocked || record.migratedFromV1) {
                    return@synchronized LegacyMigrationResult(
                        alreadyMigrated = true,
                        migratedGrants = emptyList(),
                        requiresReauthorization = false,
                        generationBumped = false,
                    )
                }

                val state = legacy.registrationState
                val blockedLegacy =
                    state in setOf("temporary", "registration", "withdrawal", "withdrawing", "withdrawn") ||
                        (legacy.expiresAtWallMs != null && legacy.expiresAtWallMs <= nowWallMs)

                if (blockedLegacy) {
                    val nextGen = record.subjectGeneration + 1L
                    saveRecord(subject, record.copy(subjectGeneration = nextGen, migratedFromV1 = true))
                    return@synchronized LegacyMigrationResult(
                        alreadyMigrated = false,
                        migratedGrants = emptyList(),
                        requiresReauthorization = true,
                        generationBumped = true,
                    )
                }

                val migrated = mutableListOf<MobileCapabilityGrant>()
                val expires = legacy.expiresAtWallMs?.takeIf { it > nowWallMs }
                val rawCreated = legacy.acceptedAtWallMs ?: nowWallMs
                val baseCreated =
                    if (expires != null && rawCreated >= expires) {
                        minOf(nowWallMs, expires - 1L)
                    } else {
                        rawCreated
                    }

                when (legacy.legacyGrant) {
                    MobileActionGrant.Calendar -> {
                        val calId = legacy.calendarId?.takeIf { it.isNotBlank() }
                        if (calId != null && expires != null) {
                            migrated.add(
                                MobileCapabilityGrant(
                                    subject = subject,
                                    capability = MobileCapability.CALENDAR,
                                    allowedOperations = setOf(MobileOperationType.CREATE),
                                    dataScope =
                                        MobileDataScope(
                                            calendarIds = setOf(calId),
                                            calendarDetailLevel = CalendarDetailLevel.BUSY_ONLY,
                                        ),
                                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                                    duration = MobileGrantDuration.TIMED_CUSTOM,
                                    allowBackground = false,
                                    allowScreenLocked = false,
                                    createdAtWallMs = baseCreated,
                                    expiresAtWallMs = expires,
                                    customDurationMs = (expires - baseCreated).coerceAtLeast(1L),
                                    revocationGeneration = record.capabilityGenerations[MobileCapability.CALENDAR] ?: 0L,
                                ),
                            )
                        }
                    }
                    MobileActionGrant.Reminders -> {
                        if (expires != null) {
                            migrated.add(
                                MobileCapabilityGrant(
                                    subject = subject,
                                    capability = MobileCapability.REMINDERS,
                                    allowedOperations =
                                        setOf(
                                            MobileOperationType.READ,
                                            MobileOperationType.CREATE,
                                            MobileOperationType.DELETE,
                                        ),
                                    dataScope = MobileDataScope(allReminders = true),
                                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                                    duration = MobileGrantDuration.TIMED_CUSTOM,
                                    allowBackground = false,
                                    allowScreenLocked = false,
                                    createdAtWallMs = baseCreated,
                                    expiresAtWallMs = expires,
                                    customDurationMs = (expires - baseCreated).coerceAtLeast(1L),
                                    revocationGeneration = record.capabilityGenerations[MobileCapability.REMINDERS] ?: 0L,
                                ),
                            )
                        }
                    }
                    null -> {
                        if (state == "registered") {
                            val readCal = legacy.readCalendarId?.takeIf { it.isNotBlank() }
                            if (readCal != null) {
                                migrated.add(
                                    MobileCapabilityGrant(
                                        subject = subject,
                                        capability = MobileCapability.CALENDAR,
                                        allowedOperations = setOf(MobileOperationType.READ),
                                        dataScope =
                                            MobileDataScope(
                                                calendarIds = setOf(readCal),
                                                calendarDetailLevel = CalendarDetailLevel.BUSY_ONLY,
                                            ),
                                        confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                                        allowBackground = false,
                                        allowScreenLocked = false,
                                        createdAtWallMs = baseCreated,
                                        revocationGeneration = record.capabilityGenerations[MobileCapability.CALENDAR] ?: 0L,
                                    ),
                                )
                            }
                            if (legacy.includeLocation) {
                                migrated.add(
                                    MobileCapabilityGrant(
                                        subject = subject,
                                        capability = MobileCapability.LOCATION,
                                        allowedOperations = setOf(MobileOperationType.READ),
                                        dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                                        confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                                        allowBackground = false,
                                        allowScreenLocked = false,
                                        createdAtWallMs = baseCreated,
                                        revocationGeneration = record.capabilityGenerations[MobileCapability.LOCATION] ?: 0L,
                                    ),
                                )
                            }
                        }
                    }
                }

                saveRecord(
                    subject,
                    record.copy(
                        migratedFromV1 = true,
                        grants = record.grants + migrated,
                    ),
                )
                LegacyMigrationResult(
                    alreadyMigrated = false,
                    migratedGrants = migrated,
                    requiresReauthorization = migrated.isEmpty(),
                    generationBumped = false,
                )
            }
        notifyChanged(subject)
        return result
    }

    /**
     * Migrates a legacy single-folder PhoneFolder grant idempotently per (subject, folderRootUri).
     * Preserves ALWAYS_ASK confirmation and NEVER revives or duplicates a folder grant after revocation.
     */
    fun migrateLegacyPhoneFolder(
        subject: MobileGrantSubject,
        folderRootUri: String,
        editable: Boolean,
        nowWallMs: Long = clockWallMs(),
    ): LegacyFolderMigrationResult {
        require(folderRootUri.isNotBlank())
        val folderKey = phoneTextDigest("folder-v1\u0000$folderRootUri")
        val result =
            synchronized(lock) {
                val record = loadRecord(subject)
                if (record.retired || subject.storageKey() in runtime.blocked || folderKey in record.migratedFolderKeys) {
                    return@synchronized LegacyFolderMigrationResult(alreadyMigrated = true, grant = null)
                }
                val ops =
                    if (editable) {
                        setOf(
                            MobileOperationType.READ,
                            MobileOperationType.CREATE,
                            MobileOperationType.UPDATE,
                            MobileOperationType.EXECUTE,
                        )
                    } else {
                        setOf(MobileOperationType.READ, MobileOperationType.EXECUTE)
                    }
                val grant =
                    MobileCapabilityGrant(
                        subject = subject,
                        capability = MobileCapability.FILES,
                        allowedOperations = ops,
                        dataScope =
                            MobileDataScope(
                                fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                                fileRoots = setOf(folderRootUri),
                                allowMultiFileWrite = false,
                            ),
                        confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = nowWallMs,
                        revocationGeneration = record.capabilityGenerations[MobileCapability.FILES] ?: 0L,
                    )
                saveRecord(
                    subject,
                    record.copy(
                        migratedFolderKeys = record.migratedFolderKeys + folderKey,
                        grants = record.grants + grant,
                    ),
                )
                LegacyFolderMigrationResult(alreadyMigrated = false, grant = grant)
            }
        if (!result.alreadyMigrated) notifyChanged(subject)
        return result
    }

    private fun loadRecord(subject: MobileGrantSubject): SubjectGrantRecord {
        val key = subject.storageKey()
        val raw = storage.read(key)
        val decoded = decodeRecord(raw)
        if (!decoded.unreadable) {
            runtime.lastSubjectGenerations.merge(key, decoded.subjectGeneration, ::maxOf)
        }
        val filtered = decoded.grants.filter { it.subject.matches(subject) }
        return decoded.copy(grants = filtered)
    }

    private fun saveRecord(
        subject: MobileGrantSubject,
        record: SubjectGrantRecord,
    ) {
        check(!record.unreadable) {
            "Cannot overwrite unreadable mobile grant policy record"
        }
        val key = subject.storageKey()
        check(storage.write(key, encodeRecord(record))) {
            "Failed to persist mobile grant policy"
        }
        runtime.lastSubjectGenerations.merge(key, record.subjectGeneration, ::maxOf)
    }

    private fun decodeRecord(raw: String?): SubjectGrantRecord {
        if (raw.isNullOrBlank()) return SubjectGrantRecord()
        return runCatching {
            val root = JSONObject(raw)
            if (root.optInt("schema_version", -1) != GRANT_STORE_SCHEMA_VERSION) {
                return SubjectGrantRecord(retired = true, unreadable = true)
            }
            val subjectGen = root.optLong("generation", 0L).coerceAtLeast(0L)
            val capGens = linkedMapOf<MobileCapability, Long>()
            root.optJSONObject("capability_generations")?.let { obj ->
                obj.keys().forEach { key ->
                    val cap = MobileCapability.fromWireKey(key)
                    val value = obj.optLong(key, -1L)
                    if (cap != null && value >= 0L) capGens[cap] = value
                }
            }
            val migrated = root.optBoolean("migrated_from_v1", false)
            val migratedFolders = linkedSetOf<String>()
            root.optJSONArray("migrated_folder_keys")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val value = arr.opt(i) as? String
                    if (!value.isNullOrBlank()) migratedFolders.add(value)
                }
            }
            val tombstones = linkedMapOf<String, Long>()
            root.optJSONObject("revoked_request_tombstones")?.let { obj ->
                obj.keys().forEach { key ->
                    val ts = obj.optLong(key, -1L)
                    if (key.isNotBlank() && ts >= 0L) tombstones[key] = ts
                }
            }
            if (root.has("retired") && root.opt("retired") !is Boolean) {
                return SubjectGrantRecord(retired = true, unreadable = true)
            }
            if (root.has("grants") && root.opt("grants") !is JSONArray) {
                return SubjectGrantRecord(retired = true, unreadable = true)
            }
            val array = root.optJSONArray("grants") ?: JSONArray()
            val grants =
                buildList {
                    for (i in 0 until array.length()) {
                        val item =
                            array.opt(i) as? JSONObject
                                ?: return SubjectGrantRecord(retired = true, unreadable = true)
                        MobileCapabilityGrant.fromJson(item)?.let(::add)
                    }
                }
            SubjectGrantRecord(
                subjectGeneration = subjectGen,
                retired = root.opt("retired") == true,
                capabilityGenerations = capGens,
                migratedFromV1 = migrated,
                migratedFolderKeys = migratedFolders,
                revokedRequestTombstones = tombstones,
                grants = grants,
            )
        }.getOrElse { SubjectGrantRecord(retired = true, unreadable = true) }
    }

    private fun encodeRecord(record: SubjectGrantRecord): String {
        val capGensObj = JSONObject()
        record.capabilityGenerations.entries
            .sortedBy { it.key.wireKey }
            .forEach { (cap, gen) -> capGensObj.put(cap.wireKey, gen) }
        val tombstonesObj = JSONObject()
        record.revokedRequestTombstones.toSortedMap().forEach { (id, ts) -> tombstonesObj.put(id, ts) }
        return JSONObject()
            .put("schema_version", GRANT_STORE_SCHEMA_VERSION)
            .put("generation", record.subjectGeneration)
            .put("retired", record.retired)
            .put("capability_generations", capGensObj)
            .put("migrated_from_v1", record.migratedFromV1)
            .put("migrated_folder_keys", JSONArray(record.migratedFolderKeys.sorted()))
            .put("revoked_request_tombstones", tombstonesObj)
            .put("grants", JSONArray(record.grants.map { it.toJson() }))
            .toString()
    }

    internal fun sharesBackingRuntimeWith(other: MobileGrantStore): Boolean = this.runtime === other.runtime

    companion object {
        fun forContext(
            context: Context,
            clockWallMs: () -> Long = System::currentTimeMillis,
        ): MobileGrantStore = MobileGrantStore(SharedPreferencesMobileGrantStorage(context), clockWallMs)
    }
}
