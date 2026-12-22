package app.hermes.android

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Phone-local keep-awake strategy (strictly separate from remote host power management).
 */
internal enum class PhoneKeepAwakeMode(
    val labelZh: String,
) {
    OFF("关闭"),
    SCREEN_WHILE_VISIBLE("仅当前页面亮屏"),
    CPU_PARTIAL_WHILE_RUNNING("运行期间保持手机 CPU 唤醒"),
}

internal enum class KeepAwakeReleaseReason(
    val labelZh: String,
) {
    USER_DISABLED("用户已关闭保持唤醒"),
    RUN_FINISHED_OR_STOPPED("当前任务已结束，已自动释放唤醒锁"),
    REVOKED_OR_SIGNED_OUT("授权撤销或退出登录，已立即释放唤醒锁"),
    POWER_SAVE_MODE("系统处于省电模式，已自动暂停手机保持唤醒"),
    LOW_BATTERY("电量偏低且未充电，已自动释放手机唤醒锁"),
    LEASE_EXPIRED("已达到单次唤醒时长上限，已自动释放"),
}

@Immutable
internal data class BatteryStatusSnapshot(
    val percent: Int = 100,
    val isCharging: Boolean = false,
    val isPowerSaveMode: Boolean = false,
)

@Immutable
internal data class PhoneKeepAwakePolicy(
    val mode: PhoneKeepAwakeMode = PhoneKeepAwakeMode.OFF,
    val maxLeaseDurationMs: Long = DEFAULT_MAX_LEASE_MS,
    val minBatteryPercent: Int = DEFAULT_MIN_BATTERY_PERCENT,
    val releaseOnPowerSave: Boolean = true,
) {
    val boundedLeaseMs: Long
        get() = maxLeaseDurationMs.coerceIn(MIN_LEASE_MS, HARD_MAX_LEASE_MS)

    companion object {
        const val MIN_LEASE_MS = 60_000L
        const val DEFAULT_MAX_LEASE_MS = 30L * 60_000L
        const val HARD_MAX_LEASE_MS = 2L * 3_600_000L
        const val DEFAULT_MIN_BATTERY_PERCENT = 15
    }
}

@Immutable
internal data class PhoneKeepAwakeState(
    val policy: PhoneKeepAwakePolicy = PhoneKeepAwakePolicy(),
    val cpuWakeLockHeld: Boolean = false,
    val keepScreenOnFlag: Boolean = false,
    val activeRunId: String? = null,
    val activeRunCount: Int = 0,
    val leaseExpiresAtMs: Long? = null,
    val lastReleaseReason: KeepAwakeReleaseReason? = null,
    val batteryGuardBlocked: Boolean = false,
)

/**
 * Remote desktop / gateway host sleep-prevention state (explicitly decoupled from phone wake-lock).
 */
internal enum class RemoteHostKeepAwakeMode(
    val wireValue: String,
    val labelZh: String,
) {
    UNSUPPORTED("unsupported", "服务端不支持"),
    DISABLED("disabled", "关闭"),
    ACTIVE_RUNS_ONLY("active_runs", "仅任务运行期间阻止宿主机休眠"),
    ALWAYS_WHILE_GATEWAY_RUNNING("always", "Gateway 运行期间保持宿主机唤醒"),
    ;

    companion object {
        fun fromWire(raw: String?): RemoteHostKeepAwakeMode {
            val norm = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == norm } ?: DISABLED
        }
    }
}

@Immutable
internal data class RemoteHostKeepAwakeState(
    val serverOrigin: String = "",
    val hostLabel: String = "",
    val supported: Boolean = false,
    val active: Boolean = false,
    val mode: RemoteHostKeepAwakeMode = RemoteHostKeepAwakeMode.UNSUPPORTED,
    val detail: String? = null,
    val updatedAtMs: Long = 0L,
)

@Immutable
internal data class KeepAwakeCombinedState(
    val phone: PhoneKeepAwakeState = PhoneKeepAwakeState(),
    val remoteHost: RemoteHostKeepAwakeState = RemoteHostKeepAwakeState(),
)

internal interface PhoneKeepAwakeBackend {
    fun acquirePartialCpuLock(timeoutMs: Long): Boolean

    fun releasePartialCpuLock()

    fun readBatteryStatus(): BatteryStatusSnapshot
}

internal interface RemoteHostKeepAwakeTransport {
    suspend fun fetchStatus(serverOrigin: String): Result<RemoteHostKeepAwakeState>

    suspend fun setMode(
        serverOrigin: String,
        mode: RemoteHostKeepAwakeMode,
    ): Result<RemoteHostKeepAwakeState>
}

/**
 * Real Android 14+ phone wake-lock & battery-state backend.
 * Always acquires `PARTIAL_WAKE_LOCK` with a finite timeout and `setReferenceCounted(false)`.
 */
internal class AndroidPhoneKeepAwakeBackend(
    context: Context,
) : PhoneKeepAwakeBackend {
    private val appContext = context.applicationContext
    private val lock = Any()
    private var wakeLock: PowerManager.WakeLock? = null

    override fun acquirePartialCpuLock(timeoutMs: Long): Boolean {
        val safeTimeout =
            timeoutMs.coerceIn(
                PhoneKeepAwakePolicy.MIN_LEASE_MS,
                PhoneKeepAwakePolicy.HARD_MAX_LEASE_MS,
            )
        val power = appContext.getSystemService(PowerManager::class.java) ?: return false
        return synchronized(lock) {
            runCatching {
                val instance =
                    wakeLock
                        ?: power
                            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                            .apply { setReferenceCounted(false) }
                            .also { wakeLock = it }
                instance.acquire(safeTimeout)
                true
            }.getOrDefault(false)
        }
    }

    override fun releasePartialCpuLock() {
        synchronized(lock) {
            runCatching {
                wakeLock?.let { wl ->
                    if (wl.isHeld) wl.release()
                }
            }
        }
    }

    override fun readBatteryStatus(): BatteryStatusSnapshot {
        val power = appContext.getSystemService(PowerManager::class.java)
        val powerSave = runCatching { power?.isPowerSaveMode == true }.getOrDefault(false)
        val batteryIntent =
            runCatching {
                appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent =
            if (level >= 0 && scale > 0) {
                ((level * 100) / scale).coerceIn(0, 100)
            } else {
                100
            }
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        return BatteryStatusSnapshot(
            percent = percent,
            isCharging = plugged != 0,
            isPowerSaveMode = powerSave,
        )
    }

    companion object {
        private const val WAKE_LOCK_TAG = "hermes:agent_run_keep_awake"
    }
}

/**
 * Coordinates Section U (`U-06`) Keep-Awake controls with strict separation between:
 * 1. **Phone wake-lock / screen-on** (bounded timeout, battery/power-save guarded, auto-released on
 *    stop, revocation, sign-out, or timeout; never auto-reacquired after revoke).
 * 2. **Remote Host keep-awake** (server-scoped, race-guarded against slow responses across server
 *    switches, never coupled to local phone battery wake-locks).
 */
internal class KeepAwakeController(
    private val phoneBackend: PhoneKeepAwakeBackend,
    private val remoteTransport: RemoteHostKeepAwakeTransport? = null,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val activeRunIds = LinkedHashSet<String>()
    private var revokedSinceLastExplicitOptIn = false
    private var activeServerOrigin = ""
    private var remoteRevision = 0L

    private val _state = MutableStateFlow(KeepAwakeCombinedState())
    val state: StateFlow<KeepAwakeCombinedState> = _state.asStateFlow()

    fun updatePhonePolicy(
        policy: PhoneKeepAwakePolicy,
        nowMs: Long = nowProvider(),
    ) {
        var releaseNow = false
        var acquireTimeout: Long? = null
        var acquireRunId: String? = null
        synchronized(lock) {
            revokedSinceLastExplicitOptIn = false
            val current = _state.value.phone
            val battery = phoneBackend.readBatteryStatus()
            val guardReason = batteryGuardReason(policy, battery)
            val hasRun = activeRunIds.isNotEmpty()
            releaseNow =
                current.cpuWakeLockHeld &&
                    (policy.mode != PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING || !hasRun || guardReason != null)
            val shouldAcquireCpu =
                policy.mode == PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING &&
                    hasRun &&
                    guardReason == null
            if (shouldAcquireCpu) {
                acquireTimeout = policy.boundedLeaseMs
                acquireRunId = activeRunIds.lastOrNull()
            }
            val nextScreenOn =
                policy.mode == PhoneKeepAwakeMode.SCREEN_WHILE_VISIBLE &&
                    hasRun &&
                    guardReason == null
            _state.value =
                _state.value.copy(
                    phone =
                        current.copy(
                            policy = policy,
                            cpuWakeLockHeld = shouldAcquireCpu,
                            keepScreenOnFlag = nextScreenOn,
                            activeRunId = activeRunIds.lastOrNull(),
                            activeRunCount = activeRunIds.size,
                            leaseExpiresAtMs =
                                if (shouldAcquireCpu || nextScreenOn) nowMs + policy.boundedLeaseMs else null,
                            lastReleaseReason =
                                when {
                                    policy.mode == PhoneKeepAwakeMode.OFF -> KeepAwakeReleaseReason.USER_DISABLED
                                    guardReason != null && hasRun -> guardReason
                                    else -> current.lastReleaseReason
                                },
                            batteryGuardBlocked =
                                guardReason != null && hasRun && policy.mode != PhoneKeepAwakeMode.OFF,
                        ),
                )
        }
        if (releaseNow) phoneBackend.releasePartialCpuLock()
        if (acquireTimeout != null && acquireRunId != null) {
            acquireCpuLockWithToctouGuard(acquireRunId!!, acquireTimeout!!)
        }
    }

    fun onRunStarted(
        runId: String,
        nowMs: Long = nowProvider(),
    ): PhoneKeepAwakeState {
        var shouldAcquireTimeout: Long? = null
        var shouldRelease = false
        synchronized(lock) {
            activeRunIds.remove(runId)
            activeRunIds.add(runId)
            val current = _state.value.phone
            val policy = current.policy
            if (revokedSinceLastExplicitOptIn || policy.mode == PhoneKeepAwakeMode.OFF) {
                shouldRelease = current.cpuWakeLockHeld
                _state.value =
                    _state.value.copy(
                        phone =
                            current.copy(
                                cpuWakeLockHeld = false,
                                keepScreenOnFlag = false,
                                activeRunId = activeRunIds.lastOrNull(),
                                activeRunCount = activeRunIds.size,
                                leaseExpiresAtMs = null,
                            ),
                    )
            } else {
                val battery = phoneBackend.readBatteryStatus()
                val guardReason = batteryGuardReason(policy, battery)
                if (guardReason != null) {
                    shouldRelease = current.cpuWakeLockHeld
                    _state.value =
                        _state.value.copy(
                            phone =
                                current.copy(
                                    cpuWakeLockHeld = false,
                                    keepScreenOnFlag = false,
                                    activeRunId = activeRunIds.lastOrNull(),
                                    activeRunCount = activeRunIds.size,
                                    leaseExpiresAtMs = null,
                                    lastReleaseReason = guardReason,
                                    batteryGuardBlocked = true,
                                ),
                        )
                } else {
                    val leaseMs = policy.boundedLeaseMs
                    if (policy.mode == PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING) {
                        shouldAcquireTimeout = leaseMs
                    } else if (current.cpuWakeLockHeld) {
                        shouldRelease = true
                    }
                    _state.value =
                        _state.value.copy(
                            phone =
                                current.copy(
                                    cpuWakeLockHeld = policy.mode == PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING,
                                    keepScreenOnFlag = policy.mode == PhoneKeepAwakeMode.SCREEN_WHILE_VISIBLE,
                                    activeRunId = activeRunIds.lastOrNull(),
                                    activeRunCount = activeRunIds.size,
                                    leaseExpiresAtMs = nowMs + leaseMs,
                                    lastReleaseReason = null,
                                    batteryGuardBlocked = false,
                                ),
                        )
                }
            }
        }

        if (shouldRelease) phoneBackend.releasePartialCpuLock()
        val acquireTimeout = shouldAcquireTimeout
        if (acquireTimeout != null) {
            acquireCpuLockWithToctouGuard(runId, acquireTimeout)
        }
        return _state.value.phone
    }

    private fun acquireCpuLockWithToctouGuard(
        runId: String,
        timeoutMs: Long,
    ) {
        val acquired = phoneBackend.acquirePartialCpuLock(timeoutMs)
        var releaseRace = false
        synchronized(lock) {
            val cur = _state.value.phone
            val stillValid =
                cur.cpuWakeLockHeld &&
                    activeRunIds.isNotEmpty() &&
                    !revokedSinceLastExplicitOptIn
            if (acquired && !stillValid) {
                // All runs stopped or revoked concurrently while acquiring; release immediately.
                releaseRace = true
            } else if (!acquired && runId in activeRunIds) {
                _state.value =
                    _state.value.copy(
                        phone = cur.copy(cpuWakeLockHeld = false, leaseExpiresAtMs = null),
                    )
            }
        }
        if (releaseRace) phoneBackend.releasePartialCpuLock()
    }

    fun onRunStopped(runId: String? = null) {
        val shouldRelease =
            synchronized(lock) {
                val current = _state.value.phone
                if (runId == null) {
                    activeRunIds.clear()
                } else {
                    activeRunIds.remove(runId)
                }
                if (activeRunIds.isNotEmpty()) {
                    _state.value =
                        _state.value.copy(
                            phone =
                                current.copy(
                                    activeRunId = activeRunIds.lastOrNull(),
                                    activeRunCount = activeRunIds.size,
                                ),
                        )
                    return@synchronized false
                }
                val hadLock = current.cpuWakeLockHeld
                _state.value =
                    _state.value.copy(
                        phone =
                            current.copy(
                                cpuWakeLockHeld = false,
                                keepScreenOnFlag = false,
                                activeRunId = null,
                                activeRunCount = 0,
                                leaseExpiresAtMs = null,
                                lastReleaseReason =
                                    if (hadLock || current.keepScreenOnFlag) {
                                        KeepAwakeReleaseReason.RUN_FINISHED_OR_STOPPED
                                    } else {
                                        current.lastReleaseReason
                                    },
                            ),
                    )
                hadLock
            }
        if (shouldRelease) phoneBackend.releasePartialCpuLock()
    }

    fun onBatteryOrClockChanged(
        battery: BatteryStatusSnapshot = phoneBackend.readBatteryStatus(),
        nowMs: Long = nowProvider(),
    ) {
        val shouldRelease =
            synchronized(lock) {
                val current = _state.value.phone
                if (!current.cpuWakeLockHeld && !current.keepScreenOnFlag) return@synchronized false
                val leaseExpired = current.leaseExpiresAtMs != null && nowMs >= current.leaseExpiresAtMs
                val reason =
                    when {
                        leaseExpired -> KeepAwakeReleaseReason.LEASE_EXPIRED
                        else -> batteryGuardReason(current.policy, battery)
                    }
                if (reason == null) return@synchronized false
                val hadLock = current.cpuWakeLockHeld
                _state.value =
                    _state.value.copy(
                        phone =
                            current.copy(
                                cpuWakeLockHeld = false,
                                keepScreenOnFlag = false,
                                leaseExpiresAtMs = null,
                                lastReleaseReason = reason,
                                batteryGuardBlocked =
                                    reason == KeepAwakeReleaseReason.LOW_BATTERY ||
                                        reason == KeepAwakeReleaseReason.POWER_SAVE_MODE,
                            ),
                    )
                hadLock
            }
        if (shouldRelease) phoneBackend.releasePartialCpuLock()
    }

    /**
     * Immediately releases phone wake-locks and marks revocation so restoring permissions or
     * battery NEVER auto-reacquires without fresh explicit user opt-in.
     */
    fun onRevokedOrSignOut() {
        val hadLock =
            synchronized(lock) {
                activeRunIds.clear()
                revokedSinceLastExplicitOptIn = true
                remoteRevision++
                activeServerOrigin = ""
                val current = _state.value.phone
                val held = current.cpuWakeLockHeld
                _state.value =
                    KeepAwakeCombinedState(
                        phone =
                            current.copy(
                                cpuWakeLockHeld = false,
                                keepScreenOnFlag = false,
                                activeRunId = null,
                                activeRunCount = 0,
                                leaseExpiresAtMs = null,
                                lastReleaseReason = KeepAwakeReleaseReason.REVOKED_OR_SIGNED_OUT,
                            ),
                        remoteHost = RemoteHostKeepAwakeState(),
                    )
                held
            }
        if (hadLock) phoneBackend.releasePartialCpuLock()
    }

    fun bindServer(
        serverOrigin: String,
        hostLabel: String = "",
    ) {
        val normalized = serverOrigin.trim().trimEnd('/')
        synchronized(lock) {
            if (activeServerOrigin == normalized) return
            activeServerOrigin = normalized
            remoteRevision++
            _state.value =
                _state.value.copy(
                    remoteHost =
                        RemoteHostKeepAwakeState(
                            serverOrigin = normalized,
                            hostLabel = hostLabel.ifBlank { normalized },
                            supported = false,
                            active = false,
                            mode = RemoteHostKeepAwakeMode.UNSUPPORTED,
                        ),
                )
        }
    }

    suspend fun refreshRemoteHostStatus(serverOrigin: String): RemoteHostKeepAwakeState {
        val normalized = serverOrigin.trim().trimEnd('/')
        val requestRev =
            synchronized(lock) {
                if (activeServerOrigin.isEmpty()) {
                    activeServerOrigin = normalized
                } else if (activeServerOrigin != normalized) {
                    // Reject stale server coroutine without mutating activeServerOrigin or revision.
                    return _state.value.remoteHost
                }
                ++remoteRevision
            }
        val transport = remoteTransport
            ?: return _state.value.remoteHost.copy(
                serverOrigin = normalized,
                supported = false,
                mode = RemoteHostKeepAwakeMode.UNSUPPORTED,
            )
        val result =
            try {
                transport.fetchStatus(normalized)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
        return synchronized(lock) {
            // Slow response guard: never overwrite state from a newer server/revision.
            if (activeServerOrigin != normalized || remoteRevision != requestRev) {
                return@synchronized _state.value.remoteHost
            }
            val next =
                result.getOrElse {
                    _state.value.remoteHost.copy(
                        serverOrigin = normalized,
                        supported = false,
                        active = false,
                        mode = RemoteHostKeepAwakeMode.UNSUPPORTED,
                        detail = "暂无法查询远端宿主机唤醒状态",
                        updatedAtMs = nowProvider(),
                    )
                }
            _state.value = _state.value.copy(remoteHost = next.copy(serverOrigin = normalized))
            _state.value.remoteHost
        }
    }

    suspend fun setRemoteHostMode(
        serverOrigin: String,
        mode: RemoteHostKeepAwakeMode,
    ): Result<RemoteHostKeepAwakeState> {
        val normalized = serverOrigin.trim().trimEnd('/')
        val requestRev =
            synchronized(lock) {
                if (activeServerOrigin.isEmpty()) {
                    activeServerOrigin = normalized
                } else if (activeServerOrigin != normalized) {
                    return Result.failure(IllegalStateException("当前连接已切换至其他服务器，已忽略旧服务器请求"))
                }
                ++remoteRevision
            }
        val transport =
            remoteTransport
                ?: return Result.failure(IllegalStateException("当前连接不支持远端宿主机保持唤醒控制"))
        val result =
            try {
                transport.setMode(normalized, mode)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
        result.onSuccess { updated ->
            synchronized(lock) {
                if (activeServerOrigin == normalized && remoteRevision == requestRev) {
                    _state.value =
                        _state.value.copy(
                            remoteHost = updated.copy(serverOrigin = normalized),
                        )
                }
            }
        }
        return result
    }

    private fun batteryGuardReason(
        policy: PhoneKeepAwakePolicy,
        battery: BatteryStatusSnapshot,
    ): KeepAwakeReleaseReason? =
        when {
            policy.releaseOnPowerSave && battery.isPowerSaveMode ->
                KeepAwakeReleaseReason.POWER_SAVE_MODE
            !battery.isCharging && battery.percent < policy.minBatteryPercent ->
                KeepAwakeReleaseReason.LOW_BATTERY
            else -> null
        }
}

/**
 * Composable effect binding Android's window-level `keepScreenOn` flag exclusively to
 * [PhoneKeepAwakeState.keepScreenOnFlag] (never acquires background CPU wake-lock).
 */
@Composable
internal fun KeepScreenAwakeEffect(keepScreenOn: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, keepScreenOn) {
        val previous = view.keepScreenOn
        view.keepScreenOn = keepScreenOn
        onDispose {
            view.keepScreenOn = previous
        }
    }
}
