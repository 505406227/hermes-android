package app.hermes.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.TimeUnit

internal const val ACTION_CONNECTOR_WAKE = "app.hermes.android.ACTION_CONNECTOR_WAKE"
internal const val EXTRA_CONNECTOR_WAKE_FLAG = "hermes_wake"
internal const val EXTRA_CONNECTOR_WAKE_DEVICE_ID = "device_id"
internal const val EXTRA_CONNECTOR_WAKE_PROFILE = "profile"
internal const val EXTRA_CONNECTOR_WAKE_RETRY_ATTEMPT = "retry_attempt"
internal const val MAX_CONNECTOR_WAKE_RETRIES = 3

private val connectorWakeDeviceIdRegex = Regex("[A-Za-z0-9_-]{1,128}")

internal data class ConnectorWakePayload(
    val deviceId: String,
    val profile: String? = null,
) {
    init {
        require(connectorWakeDeviceIdRegex.matches(deviceId)) { "Invalid wake device_id" }
        require(profile == null || nativeProfileName.matches(profile)) { "Invalid wake profile" }
    }

    override fun toString(): String = "ConnectorWakePayload(deviceId=$deviceId, profile=${profile ?: "default"})"
}

/**
 * Parses the silent FCM data wake emitted by `relay/server.py` (`POST /devices/{device_id}/wake`):
 * `{"hermes_wake": "1", "device_id": "<id>"}`. Returns null for any invalid or non-wake payload.
 */
internal fun parseConnectorWakePayload(data: Map<String, String>): ConnectorWakePayload? {
    if (data[EXTRA_CONNECTOR_WAKE_FLAG]?.trim() != "1") return null
    val deviceId = data[EXTRA_CONNECTOR_WAKE_DEVICE_ID]?.trim().orEmpty()
    if (!connectorWakeDeviceIdRegex.matches(deviceId)) return null
    val rawProfile = data[EXTRA_CONNECTOR_WAKE_PROFILE]?.trim().orEmpty()
    val profile =
        if (rawProfile.isEmpty()) {
            null
        } else if (nativeProfileName.matches(rawProfile)) {
            rawProfile
        } else {
            return null
        }
    return ConnectorWakePayload(deviceId = deviceId, profile = profile)
}

internal sealed interface ConnectorWakeDispatchOutcome {
    data object IgnoredInvalidPayload : ConnectorWakeDispatchOutcome

    data object IgnoredUnauthorizedSender : ConnectorWakeDispatchOutcome

    data object IgnoredNotEligible : ConnectorWakeDispatchOutcome

    data object IgnoredDeviceMismatch : ConnectorWakeDispatchOutcome

    data object IgnoredProfileMismatch : ConnectorWakeDispatchOutcome

    data object NudgedRunningService : ConnectorWakeDispatchOutcome

    data class EnqueuedExpeditedWorker(
        val uniqueWorkName: String,
    ) : ConnectorWakeDispatchOutcome
}

internal sealed interface ConnectorWakeRunResult {
    data class Processed(
        val handledCount: Int,
    ) : ConnectorWakeRunResult

    data object SkippedIneligible : ConnectorWakeRunResult

    data object SkippedDeviceMismatch : ConnectorWakeRunResult

    data object SkippedProfileMismatch : ConnectorWakeRunResult

    data object TerminalAuthFailure : ConnectorWakeRunResult

    data class TerminalProtocolFailure(
        val httpCode: Int,
        val reason: String,
    ) : ConnectorWakeRunResult

    data class RetryableFailure(
        val reason: String,
        val retryAfterMs: Long? = null,
    ) : ConnectorWakeRunResult
}

/**
 * Validates and dispatches silent FCM connector wakes (`{"hermes_wake": "1", "device_id": ...}`).
 * Fail-closed: never wakes or schedules work unless the active binding matches `device_id` AND
 * `MobileGrantPolicy` explicitly grants `allowBackground` (and `allowScreenLocked` if locked).
 */
internal object MobileConnectorWakeHandler {
    fun handleFcmData(
        context: Context,
        data: Map<String, String>,
        senderAuthorized: Boolean,
        scheduler: RelayWorkScheduler = AndroidWorkManagerScheduler(context),
        bindingProvider: () -> ConnectorBackgroundBinding? = {
            MobileConnectorBackgroundRegistry.restoreOrCurrentBinding(
                context = context.applicationContext,
                expectedDeviceId = data[EXTRA_CONNECTOR_WAKE_DEVICE_ID]?.trim()?.ifEmpty { null },
                expectedProfile = data[EXTRA_CONNECTOR_WAKE_PROFILE]?.trim()?.ifEmpty { null },
            )
        },
        nudgeRunningService: () -> Boolean = { MobileConnectorBackgroundRegistry.nudgeRunning() },
        clockWallMs: () -> Long = System::currentTimeMillis,
    ): ConnectorWakeDispatchOutcome {
        if (!senderAuthorized) return ConnectorWakeDispatchOutcome.IgnoredUnauthorizedSender
        val payload = parseConnectorWakePayload(data) ?: return ConnectorWakeDispatchOutcome.IgnoredInvalidPayload
        return dispatch(
            payload = payload,
            scheduler = scheduler,
            bindingProvider = bindingProvider,
            nudgeRunningService = nudgeRunningService,
            clockWallMs = clockWallMs,
        )
    }

    fun dispatch(
        payload: ConnectorWakePayload,
        scheduler: RelayWorkScheduler,
        bindingProvider: () -> ConnectorBackgroundBinding? = { MobileConnectorBackgroundRegistry.currentBinding() },
        nudgeRunningService: () -> Boolean = { MobileConnectorBackgroundRegistry.nudgeRunning() },
        clockWallMs: () -> Long = System::currentTimeMillis,
    ): ConnectorWakeDispatchOutcome {
        val binding = bindingProvider() ?: return ConnectorWakeDispatchOutcome.IgnoredNotEligible
        if (!binding.current) return ConnectorWakeDispatchOutcome.IgnoredNotEligible
        if (binding.deviceId != payload.deviceId) {
            return ConnectorWakeDispatchOutcome.IgnoredDeviceMismatch
        }
        if (payload.profile != null && payload.profile != binding.subject.botProfile) {
            return ConnectorWakeDispatchOutcome.IgnoredProfileMismatch
        }
        val eligibility =
            evaluateConnectorBackgroundEligibility(
                store = binding.store,
                subject = binding.subject,
                screenUnlocked = binding.phoneLock.unlocked(),
                nowWallMs = clockWallMs(),
                availableCalendarIds = binding.availableCalendarIds(),
                calendarAliasResolver = binding.calendarAliasResolver,
                writableCalendarIds = binding.writableCalendarIds(),
            )
        if (!eligibility.canRunNow) {
            return ConnectorWakeDispatchOutcome.IgnoredNotEligible
        }
        if (MobileConnectorBackgroundRegistry.isForegroundReceiverActiveFor(binding.subject)) {
            MobileConnectorBackgroundRegistry.nudgeForegroundReceiverFor(binding.subject)
            return ConnectorWakeDispatchOutcome.NudgedRunningService
        }
        if (nudgeRunningService()) {
            return ConnectorWakeDispatchOutcome.NudgedRunningService
        }
        val workName = connectorWakeWorkName(payload.deviceId)
        scheduler.enqueueConnectorWake(
            uniqueWorkName = workName,
            request = buildConnectorWakeWorkRequest(payload.deviceId, payload.profile),
        )
        return ConnectorWakeDispatchOutcome.EnqueuedExpeditedWorker(workName)
    }

    /**
     * Core execution body for [MobileConnectorWakeWorker], re-checking background/lock grants
     * and revocation tombstones at execution time so revoked requests are never executed.
     */
    suspend fun executeWakePass(
        payload: ConnectorWakePayload,
        binding: ConnectorBackgroundBinding?,
        clockWallMs: () -> Long = System::currentTimeMillis,
    ): ConnectorWakeRunResult {
        if (binding == null || !binding.current) return ConnectorWakeRunResult.SkippedIneligible
        if (binding.deviceId != payload.deviceId) return ConnectorWakeRunResult.SkippedDeviceMismatch
        if (payload.profile != null && payload.profile != binding.subject.botProfile) {
            return ConnectorWakeRunResult.SkippedProfileMismatch
        }

        val unlocked = binding.phoneLock.unlocked()
        val eligibility =
            evaluateConnectorBackgroundEligibility(
                store = binding.store,
                subject = binding.subject,
                screenUnlocked = unlocked,
                nowWallMs = clockWallMs(),
                availableCalendarIds = binding.availableCalendarIds(),
                calendarAliasResolver = binding.calendarAliasResolver,
                writableCalendarIds = binding.writableCalendarIds(),
            )
        if (!eligibility.canRunNow) return ConnectorWakeRunResult.SkippedIneligible
        if (MobileConnectorBackgroundRegistry.isForegroundReceiverActiveFor(binding.subject)) {
            MobileConnectorBackgroundRegistry.nudgeForegroundReceiverFor(binding.subject)
            return ConnectorWakeRunResult.SkippedIneligible
        }
        if (MobileConnectorBackgroundRegistry.isServiceRuntimeActiveFor(binding.subject)) {
            MobileConnectorBackgroundRegistry.nudgeRunningRuntimeFor(binding.subject)
            return ConnectorWakeRunResult.SkippedIneligible
        }
        if (!MobileConnectorBackgroundRegistry.tryBeginPendingClaim(binding.subject)) {
            return ConnectorWakeRunResult.SkippedIneligible
        }

        val claimSessionEpoch = binding.sessionEpochProvider()
        val claimObservedSec = clockWallMs() / 1_000.0
        val grantsAtClaim: MobileClaimGrants
        val claimed =
            try {
                grantsAtClaim = binding.store.claimGrants(binding.subject, clockWallMs())
                binding.transport.claimPending().map { it.withClaimedAtIfMissing(claimObservedSec) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MobileDeviceTokenRequiredException) {
                binding.onAuthExpired()
                return ConnectorWakeRunResult.TerminalAuthFailure
            } catch (_: MobileDeviceTokenRejectedException) {
                return ConnectorWakeRunResult.TerminalAuthFailure
            } catch (busy: MobileConnectorBusyException) {
                return ConnectorWakeRunResult.RetryableFailure(busy.message.orEmpty(), busy.retryAfterMs)
            } catch (protocol: MobileConnectorProtocolException) {
                return if (protocol.httpCode == 429 || protocol.httpCode in 500..599) {
                    ConnectorWakeRunResult.RetryableFailure(protocol.message.orEmpty(), protocol.retryAfterMs)
                } else {
                    ConnectorWakeRunResult.TerminalProtocolFailure(protocol.httpCode, protocol.message.orEmpty())
                }
            } catch (api: ApiException) {
                val code = api.httpCode
                return when {
                    code == 401 -> {
                        binding.onAuthExpired()
                        ConnectorWakeRunResult.TerminalAuthFailure
                    }
                    code == 403 -> ConnectorWakeRunResult.TerminalAuthFailure
                    code == 0 || code == 429 || code in 500..599 ->
                        ConnectorWakeRunResult.RetryableFailure(
                            api.message.orEmpty(),
                            retryAfterMillis(api.retryAfterHeader, null),
                        )
                    else -> ConnectorWakeRunResult.TerminalProtocolFailure(code, api.message.orEmpty())
                }
            } catch (io: IOException) {
                return ConnectorWakeRunResult.RetryableFailure(io.message.orEmpty())
            } finally {
                MobileConnectorBackgroundRegistry.endPendingClaim(binding.subject)
            }

        if (!binding.current || binding.sessionEpochProvider() != claimSessionEpoch) {
            binding.coordinator.recordRevokedFence(binding.subject, claimed.map { it.id }, clockWallMs())
            return ConnectorWakeRunResult.SkippedIneligible
        }
        claimed.forEach { request ->
            binding.coordinator.registerClaimedLease(
                binding.subject,
                request.id,
                request.lease,
                clockWallMs(),
                connectorOperationCapability(request.operation)?.let(grantsAtClaim::forCapability),
            )
        }

        val remainingIds = claimed.mapTo(linkedSetOf()) { it.id }
        var handled = 0
        for (request in claimed) {
            if (!binding.current || binding.sessionEpochProvider() != claimSessionEpoch) {
                binding.coordinator.recordRevokedFence(binding.subject, remainingIds, clockWallMs())
                break
            }
            val nowUnlocked = binding.phoneLock.unlocked()
            val liveEligibility =
                evaluateConnectorBackgroundEligibility(
                    store = binding.store,
                    subject = binding.subject,
                    screenUnlocked = nowUnlocked,
                    nowWallMs = clockWallMs(),
                    availableCalendarIds = binding.availableCalendarIds(),
                    calendarAliasResolver = binding.calendarAliasResolver,
                    writableCalendarIds = binding.writableCalendarIds(),
                )
            if (!liveEligibility.canRunNow) {
                binding.coordinator.recordRevokedFence(binding.subject, remainingIds, clockWallMs())
                break
            }
            if (request.profile != binding.subject.botProfile || request.deviceId != binding.deviceId) {
                remainingIds.remove(request.id)
                continue
            }
            if (request.isExpiredAt(clockWallMs())) {
                remainingIds.remove(request.id)
                continue
            }
            if (binding.coordinator.isRequestRevoked(binding.subject, request.id) ||
                !binding.coordinator.acceptClaim(binding.subject, request.id, request.lease, clockWallMs())
            ) {
                remainingIds.remove(request.id)
                continue
            }
            val requiredCapability = connectorOperationCapability(request.operation)
            if (requiredCapability == null || requiredCapability !in liveEligibility.eligibleCapabilities) {
                remainingIds.remove(request.id)
                val now = clockWallMs()
                if (requiredCapability != null &&
                    hasForegroundPermittingGrant(binding.store, binding.subject, requiredCapability, now, request.operation)
                ) {
                    val evicted =
                        MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(
                            subject = binding.subject,
                            request = request,
                            claimedSessionEpoch = claimSessionEpoch,
                            currentSessionEpochProvider = binding.sessionEpochProvider,
                            source = binding,
                            clockWallMs = clockWallMs,
                        )
                    if (evicted != null) {
                        binding.coordinator.recordRevokedFence(binding.subject, listOf(evicted.id), now)
                    }
                } else {
                    binding.coordinator.recordRevokedFence(binding.subject, listOf(request.id), now)
                }
                continue
            }
            if (requiresForegroundConfirmation(binding.store, binding.subject, request.operation, clockWallMs())) {
                remainingIds.remove(request.id)
                val now = clockWallMs()
                val evicted =
                    MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(
                        subject = binding.subject,
                        request = request,
                        claimedSessionEpoch = claimSessionEpoch,
                        currentSessionEpochProvider = binding.sessionEpochProvider,
                        source = binding,
                        clockWallMs = clockWallMs,
                    )
                if (evicted != null) {
                    binding.coordinator.recordRevokedFence(binding.subject, listOf(evicted.id), now)
                }
                continue
            }
            try {
                val outcome = binding.transport.executeAndSubmit(request, nowUnlocked, claimSessionEpoch)
                val invalidated = !binding.current || binding.sessionEpochProvider() != claimSessionEpoch
                val supersededLease = !binding.coordinator.isCurrentLease(binding.subject, request.id, request.lease)
                when {
                    outcome is ConnectorBackgroundExecResult.Completed -> {
                        remainingIds.remove(request.id)
                        handled++
                    }
                    outcome is ConnectorBackgroundExecResult.SkippedRevoked -> {
                        if (!supersededLease || invalidated) {
                            binding.coordinator.recordRevokedFence(binding.subject, listOf(request.id), clockWallMs())
                        }
                        remainingIds.remove(request.id)
                    }
                    invalidated -> Unit
                    else -> remainingIds.remove(request.id)
                }
                if (invalidated) {
                    binding.coordinator.recordRevokedFence(binding.subject, remainingIds, clockWallMs())
                    break
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MobileDeviceTokenRequiredException) {
                binding.coordinator.recordRevokedFence(binding.subject, remainingIds, clockWallMs())
                binding.onAuthExpired()
                return ConnectorWakeRunResult.TerminalAuthFailure
            } catch (_: MobileDeviceTokenRejectedException) {
                binding.coordinator.recordRevokedFence(binding.subject, remainingIds, clockWallMs())
                return ConnectorWakeRunResult.TerminalAuthFailure
            } catch (busy: MobileConnectorBusyException) {
                if (!binding.current || binding.sessionEpochProvider() != claimSessionEpoch) {
                    binding.coordinator.recordRevokedFence(binding.subject, remainingIds, clockWallMs())
                }
                return ConnectorWakeRunResult.RetryableFailure(busy.message.orEmpty(), busy.retryAfterMs)
            } catch (protocol: MobileConnectorProtocolException) {
                val retryable = protocol.httpCode == 429 || protocol.httpCode in 500..599
                if (!retryable || !binding.current || binding.sessionEpochProvider() != claimSessionEpoch) {
                    binding.coordinator.recordRevokedFence(binding.subject, remainingIds, clockWallMs())
                }
                return if (retryable) {
                    ConnectorWakeRunResult.RetryableFailure(protocol.message.orEmpty(), protocol.retryAfterMs)
                } else {
                    ConnectorWakeRunResult.TerminalProtocolFailure(protocol.httpCode, protocol.message.orEmpty())
                }
            } catch (api: ApiException) {
                val code = api.httpCode
                val retryable = code == 0 || code == 429 || code in 500..599
                if (!retryable || !binding.current || binding.sessionEpochProvider() != claimSessionEpoch) {
                    binding.coordinator.recordRevokedFence(binding.subject, remainingIds, clockWallMs())
                }
                return when {
                    code == 401 -> {
                        binding.onAuthExpired()
                        ConnectorWakeRunResult.TerminalAuthFailure
                    }
                    code == 403 -> ConnectorWakeRunResult.TerminalAuthFailure
                    retryable ->
                        ConnectorWakeRunResult.RetryableFailure(
                            api.message.orEmpty(),
                            retryAfterMillis(api.retryAfterHeader, null),
                        )
                    else -> ConnectorWakeRunResult.TerminalProtocolFailure(code, api.message.orEmpty())
                }
            } catch (io: IOException) {
                if (!binding.current || binding.sessionEpochProvider() != claimSessionEpoch) {
                    binding.coordinator.recordRevokedFence(binding.subject, remainingIds, clockWallMs())
                }
                return ConnectorWakeRunResult.RetryableFailure(io.message.orEmpty())
            }
        }
        return ConnectorWakeRunResult.Processed(handled)
    }
}

/**
 * Expedited WorkManager worker triggered by [MobileConnectorWakeHandler] to claim and execute
 * authorized pending `mobile_*` tool requests without requiring an open chat UI.
 */
class MobileConnectorWakeWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val deviceId = inputData.getString(EXTRA_CONNECTOR_WAKE_DEVICE_ID)?.trim().orEmpty()
        val profile = inputData.getString(EXTRA_CONNECTOR_WAKE_PROFILE)?.trim()?.ifEmpty { null }
        val scheduledAttempt = inputData.getInt(EXTRA_CONNECTOR_WAKE_RETRY_ATTEMPT, 0)
        val effectiveAttempt = scheduledAttempt + runAttemptCount
        val payload =
            runCatching { ConnectorWakePayload(deviceId = deviceId, profile = profile) }.getOrNull()
                ?: return Result.failure()

        val outcome =
            MobileConnectorWakeHandler.executeWakePass(
                payload = payload,
                binding =
                    MobileConnectorBackgroundRegistry.restoreOrCurrentBinding(
                        context = applicationContext,
                        expectedDeviceId = payload.deviceId,
                        expectedProfile = payload.profile,
                    ),
            )
        return when (outcome) {
            is ConnectorWakeRunResult.Processed -> Result.success()
            ConnectorWakeRunResult.SkippedIneligible -> Result.success()
            ConnectorWakeRunResult.SkippedDeviceMismatch -> Result.success()
            ConnectorWakeRunResult.SkippedProfileMismatch -> Result.success()
            ConnectorWakeRunResult.TerminalAuthFailure -> Result.success()
            is ConnectorWakeRunResult.TerminalProtocolFailure -> Result.success()
            is ConnectorWakeRunResult.RetryableFailure -> {
                if (effectiveAttempt >= MAX_CONNECTOR_WAKE_RETRIES) return Result.failure()
                val delayMs = outcome.retryAfterMs?.takeIf { it > 0L }
                if (delayMs != null) {
                    val delayed =
                        buildConnectorWakeWorkRequest(
                            deviceId = payload.deviceId,
                            profile = payload.profile,
                            initialDelayMs = delayMs,
                            retryAttempt = effectiveAttempt + 1,
                        )
                    val scheduled =
                        runCatching {
                            WorkManager
                                .getInstance(applicationContext)
                                .enqueueUniqueWork(
                                    connectorWakeWorkName(payload.deviceId),
                                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                                    delayed,
                                ).result
                                .get(5, TimeUnit.SECONDS)
                            true
                        }.getOrDefault(false)
                    if (scheduled) Result.success() else Result.retry()
                } else {
                    Result.retry()
                }
            }
        }
    }
}

/**
 * Internal non-exported broadcast receiver accepting explicit in-app wake intents
 * (`app.hermes.android.ACTION_CONNECTOR_WAKE`). For FCM pushes, `RelayMessagingService` calls
 * [MobileConnectorWakeHandler.handleFcmData] directly after verifying Firebase sender authority.
 */
class MobileConnectorWakeReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent?,
    ) {
        if (intent?.action != ACTION_CONNECTOR_WAKE) return
        val data =
            buildMap {
                intent.getStringExtra(EXTRA_CONNECTOR_WAKE_FLAG)?.let { put(EXTRA_CONNECTOR_WAKE_FLAG, it) }
                intent.getStringExtra(EXTRA_CONNECTOR_WAKE_DEVICE_ID)?.let { put(EXTRA_CONNECTOR_WAKE_DEVICE_ID, it) }
                intent.getStringExtra(EXTRA_CONNECTOR_WAKE_PROFILE)?.let { put(EXTRA_CONNECTOR_WAKE_PROFILE, it) }
            }
        // Only honor explicit same-package broadcasts for this non-exported receiver.
        val samePackage = intent.component?.packageName == context.packageName || intent.`package` == context.packageName
        if (!samePackage) return
        val app = context.applicationContext
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                MobileConnectorWakeHandler.handleFcmData(
                    context = app,
                    data = data,
                    senderAuthorized = true,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Fail-closed if background wake restore or scheduling fails.
            } finally {
                pendingResult.finish()
            }
        }
    }
}
