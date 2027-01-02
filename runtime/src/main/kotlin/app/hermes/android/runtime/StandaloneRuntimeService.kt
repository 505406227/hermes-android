package app.hermes.android.runtime

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import app.hermes.android.runtime.contract.CallerAuthDecision
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeOperation
import app.hermes.android.runtime.contract.RuntimePingResponse
import app.hermes.android.runtime.contract.RuntimeRevokeResponse
import app.hermes.android.runtime.contract.RuntimeStopResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import app.hermes.android.runtime.contract.SigningCertPin
import app.hermes.android.runtime.contract.StandaloneRuntimeGrantAuthorizer
import app.hermes.android.runtime.contract.StandaloneRuntimePolicy
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import java.security.SecureRandom
import java.util.Locale

/**
 * Slice-1 dual-UID standalone runtime service.
 *
 * Intentionally carries zero duplicated PRoot, chat, or tool business logic. It proves:
 * - distinct-UID Binder separation (no `android:sharedUserId`),
 * - signature permission + pinned SHA-256 signing certificate verification,
 * - canonical scoped grant enforcement with immediate revocation and generation bumps,
 * - explicit stop that drops all issued leases and refuses subsequent ticket issuance.
 *
 * Slice 2 replaces the in-session scope latch and opaque leases with the extracted shared engine.
 */
class StandaloneRuntimeService : Service() {
    private val random = SecureRandom()
    private val state = RuntimeSessionState()

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int = START_NOT_STICKY

    override fun onBind(intent: Intent): IBinder =
        object : Binder() {
            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int,
            ): Boolean {
                if (code !in StandaloneRuntimeProtocol.TX_PING..StandaloneRuntimeProtocol.TX_STOP) {
                    return super.onTransact(code, data, reply, flags)
                }
                if ((flags and IBinder.FLAG_ONEWAY) != 0 || reply == null) {
                    throw SecurityException("One-way transactions are not allowed")
                }
                data.enforceInterface(StandaloneRuntimeProtocol.DESCRIPTOR)
                if (data.dataAvail() > StandaloneRuntimeProtocol.MAX_PARCEL_BYTES) {
                    throw SecurityException("Transaction parcel exceeds maximum allowed size")
                }

                val grantJson = readBoundedString(data, StandaloneRuntimeProtocol.MAX_GRANT_JSON_LENGTH, "grantJson")
                val expectedUserId = readBoundedString(data, StandaloneRuntimeProtocol.MAX_ID_LENGTH, "expectedUserId")
                val expectedDeviceId =
                    readBoundedString(data, StandaloneRuntimeProtocol.MAX_ID_LENGTH, "expectedDeviceId")
                val expectedBotScope =
                    readBoundedString(data, StandaloneRuntimeProtocol.MAX_ID_LENGTH, "expectedBotScope")
                var targetGrantId = ""
                var bumpGeneration = false
                if (code == StandaloneRuntimeProtocol.TX_REVOKE_GRANT) {
                    targetGrantId = readBoundedString(data, StandaloneRuntimeProtocol.MAX_ID_LENGTH, "targetGrantId")
                    bumpGeneration =
                        when (data.readInt()) {
                            0 -> false
                            1 -> true
                            else -> throw SecurityException("Invalid bumpGeneration flag")
                        }
                }
                if (data.dataAvail() != 0) {
                    throw SecurityException("Unexpected trailing parcel data")
                }

                val grant =
                    try {
                        RuntimeIpcGrant.fromJsonString(grantJson)
                    } catch (failure: RuntimeException) {
                        throw SecurityException("Invalid standalone runtime grant payload", failure)
                    }

                val callingUid = Binder.getCallingUid()
                val serviceUid = Process.myUid()
                if (callingUid == serviceUid) {
                    throw SecurityException("Same-UID caller rejected")
                }

                val pinnedDigests = resolvePinnedHostCertDigests()
                val callerDigests = verifyCallingPackagesAndCerts(callingUid, pinnedDigests)
                val op =
                    when (code) {
                        StandaloneRuntimeProtocol.TX_PING -> RuntimeOperation.PING
                        StandaloneRuntimeProtocol.TX_ISSUE_TICKET -> RuntimeOperation.ISSUE_TICKET
                        StandaloneRuntimeProtocol.TX_REVOKE_GRANT -> RuntimeOperation.REVOKE_GRANT
                        StandaloneRuntimeProtocol.TX_STOP -> RuntimeOperation.STOP
                        else -> throw SecurityException("Unsupported transaction code")
                    }
                val requestScope = SessionScope(expectedUserId, expectedDeviceId, expectedBotScope)
                val nowEpochMs = System.currentTimeMillis()
                val responseJson =
                    executeAuthorized(
                        code = code,
                        serviceUid = serviceUid,
                        callingUid = callingUid,
                        callerDigests = callerDigests,
                        pinnedDigests = pinnedDigests,
                        grant = grant,
                        op = op,
                        requestScope = requestScope,
                        targetGrantId = targetGrantId,
                        bumpGeneration = bumpGeneration,
                        nowEpochMs = nowEpochMs,
                    )

                reply.writeNoException()
                reply.writeString(responseJson)
                return true
            }
        }

    override fun onUnbind(intent: Intent?): Boolean {
        synchronized(state.lock) {
            state.issuedTickets.clear()
        }
        return false
    }

    override fun onDestroy() {
        synchronized(state.lock) {
            state.stopped = true
            state.issuedTickets.clear()
        }
        super.onDestroy()
    }

    private fun executeAuthorized(
        code: Int,
        serviceUid: Int,
        callingUid: Int,
        callerDigests: Set<String>,
        pinnedDigests: Set<String>,
        grant: RuntimeIpcGrant,
        op: RuntimeOperation,
        requestScope: SessionScope,
        targetGrantId: String,
        bumpGeneration: Boolean,
        nowEpochMs: Long,
    ): String =
        synchronized(state.lock) {
            val decision =
                StandaloneRuntimePolicy.authorizeCaller(
                    serviceUid = serviceUid,
                    callingUid = callingUid,
                    hasSignaturePermission = true,
                    callerCertDigests = callerDigests,
                    pinnedCertDigests = pinnedDigests,
                    grant = grant,
                    op = op,
                    expectedUserId = requestScope.userId,
                    expectedDeviceId = requestScope.deviceId,
                    expectedBotScope = requestScope.botScope,
                    nowEpochMs = nowEpochMs,
                    activeMinGeneration = state.authorizer.minActiveGeneration(),
                    revokedGrantIds = state.authorizer.revokedSnapshot(),
                )
            if (decision is CallerAuthDecision.Denied) {
                throw SecurityException("Standalone runtime denied: ${decision.reason}")
            }

            // Slice 1 anchors the session scope to the first authorized request for this service instance.
            val currentScope = state.boundScope
            if (currentScope != null && currentScope != requestScope) {
                throw SecurityException("Standalone runtime denied: session_scope_mismatch")
            }
            if (currentScope == null) {
                state.boundScope = requestScope
            }

            when (code) {
                StandaloneRuntimeProtocol.TX_PING -> {
                    pruneExpiredTicketsLocked(nowEpochMs)
                    RuntimePingResponse(
                        serviceUid = serviceUid,
                        callingUid = callingUid,
                        stopped = state.stopped,
                        minGeneration = state.authorizer.minActiveGeneration(),
                        activeTicketCount = state.issuedTickets.size,
                    ).toJsonString()
                }
                StandaloneRuntimeProtocol.TX_ISSUE_TICKET -> {
                    if (state.stopped) {
                        throw SecurityException("Standalone runtime denied: stopped")
                    }
                    pruneExpiredTicketsLocked(nowEpochMs)
                    if (state.issuedTickets.size >= MAX_ACTIVE_TICKETS) {
                        throw SecurityException("Standalone runtime denied: ticket_limit_reached")
                    }
                    val ticketId = nextTicketToken()
                    state.issuedTickets[ticketId] =
                        IssuedTicket(
                            ticketId = ticketId,
                            grantId = grant.grantId,
                            generation = grant.revocationGeneration,
                            expiresAtEpochMs = grant.expiresAtEpochMs,
                        )
                    RuntimeTicketResponse(
                        ticketId = ticketId,
                        grantId = grant.grantId,
                        generation = grant.revocationGeneration,
                        expiresAtEpochMs = grant.expiresAtEpochMs,
                        serviceUid = serviceUid,
                        callingUid = callingUid,
                    ).toJsonString()
                }
                StandaloneRuntimeProtocol.TX_REVOKE_GRANT -> {
                    if (targetGrantId.isEmpty() && !bumpGeneration) {
                        throw SecurityException("Standalone runtime denied: empty_revoke_request")
                    }
                    var dropped = 0
                    if (targetGrantId.isNotEmpty()) {
                        if (!StandaloneRuntimeProtocol.isValidIdentifier(targetGrantId)) {
                            throw SecurityException("Standalone runtime denied: invalid_target_grant_id")
                        }
                        state.authorizer.revoke(targetGrantId)
                        dropped += removeTicketsLocked { it.grantId == targetGrantId }
                    }
                    if (bumpGeneration) {
                        val minGeneration = state.authorizer.bumpGeneration()
                        dropped += removeTicketsLocked { it.generation < minGeneration }
                    }
                    RuntimeRevokeResponse(
                        revokedGrantId = targetGrantId,
                        minGeneration = state.authorizer.minActiveGeneration(),
                        droppedTickets = dropped,
                    ).toJsonString()
                }
                StandaloneRuntimeProtocol.TX_STOP -> {
                    state.stopped = true
                    val dropped = state.issuedTickets.size
                    state.issuedTickets.clear()
                    RuntimeStopResponse(
                        stopped = true,
                        droppedTickets = dropped,
                        minGeneration = state.authorizer.minActiveGeneration(),
                        serviceUid = serviceUid,
                        callingUid = callingUid,
                    ).toJsonString()
                }
                else -> throw SecurityException("Standalone runtime denied: unsupported_operation")
            }
        }

    private fun resolvePinnedHostCertDigests(): Set<String> {
        val configured = BuildConfig.PINNED_HOST_CERT_SHA256
        if (configured.isNotBlank()) {
            // Invalid non-blank pin configuration fails closed instead of falling back to debug self-pin.
            return SigningCertPin.parsePinnedDigests(configured)
        }
        return if (BuildConfig.DEBUG) {
            currentSignerDigestsForPackage(packageName)
        } else {
            emptySet()
        }
    }

    private fun verifyCallingPackagesAndCerts(
        callingUid: Int,
        pinnedDigests: Set<String>,
    ): Set<String> {
        if (pinnedDigests.isEmpty()) {
            throw SecurityException("Standalone runtime host certificate pins are not configured")
        }
        if (checkCallingPermission(StandaloneRuntimeProtocol.BIND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Caller lacks BIND_STANDALONE_RUNTIME permission")
        }
        val callingPackages =
            packageManager.getPackagesForUid(callingUid)?.takeIf { it.isNotEmpty() }
                ?: throw SecurityException("Unable to resolve calling packages")

        val collectedDigests = linkedSetOf<String>()
        for (pkg in callingPackages) {
            val permissionState = packageManager.checkPermission(StandaloneRuntimeProtocol.BIND_PERMISSION, pkg)
            if (permissionState != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Calling package lacks BIND_STANDALONE_RUNTIME permission")
            }
            val pkgDigests = currentSignerDigestsForPackage(pkg)
            if (pkgDigests.isEmpty()) {
                throw SecurityException("Calling package signing certificate unavailable")
            }
            val allSignersPinned =
                pkgDigests.all { digest -> SigningCertPin.matchesAnyPinnedCert(setOf(digest), pinnedDigests) }
            if (!allSignersPinned) {
                throw SecurityException("Calling package signing certificate does not match pinned digest")
            }
            collectedDigests.addAll(pkgDigests)
        }
        return collectedDigests
    }

    private fun currentSignerDigestsForPackage(pkg: String): Set<String> {
        val info =
            try {
                packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            } catch (_: PackageManager.NameNotFoundException) {
                return emptySet()
            }
        val signingInfo = info.signingInfo ?: return emptySet()
        // Check current APK signers only; never accept rotated-out historical certificates.
        val signers = signingInfo.apkContentsSigners ?: return emptySet()
        if (signers.isEmpty()) return emptySet()
        val digests = linkedSetOf<String>()
        for (signature in signers) {
            val bytes = signature.toByteArray()
            if (bytes.isEmpty()) return emptySet()
            digests.add(SigningCertPin.sha256Hex(bytes))
        }
        return digests
    }

    private fun pruneExpiredTicketsLocked(nowEpochMs: Long) {
        removeTicketsLocked { it.expiresAtEpochMs <= nowEpochMs }
    }

    private fun removeTicketsLocked(predicate: (IssuedTicket) -> Boolean): Int {
        var removed = 0
        val iterator = state.issuedTickets.entries.iterator()
        while (iterator.hasNext()) {
            if (predicate(iterator.next().value)) {
                iterator.remove()
                removed += 1
            }
        }
        return removed
    }

    private fun nextTicketToken(): String {
        val bytes = ByteArray(TICKET_BYTES)
        random.nextBytes(bytes)
        return bytes.joinToString("") { byte -> "%02x".format(Locale.ROOT, byte) }
    }

    private fun readBoundedString(
        data: Parcel,
        maxLength: Int,
        fieldName: String,
    ): String {
        val value = data.readString() ?: throw SecurityException("Missing parcel field: $fieldName")
        if (value.length > maxLength) {
            throw SecurityException("Parcel field exceeds max length: $fieldName")
        }
        return value
    }

    private data class SessionScope(
        val userId: String,
        val deviceId: String,
        val botScope: String,
    )

    private data class IssuedTicket(
        val ticketId: String,
        val grantId: String,
        val generation: Long,
        val expiresAtEpochMs: Long,
    )

    private class RuntimeSessionState {
        val lock = Any()
        val authorizer = StandaloneRuntimeGrantAuthorizer()
        val issuedTickets = linkedMapOf<String, IssuedTicket>()
        var boundScope: SessionScope? = null
        var stopped: Boolean = false
    }

    private companion object {
        const val MAX_ACTIVE_TICKETS = 256
        const val TICKET_BYTES = 32
    }
}
