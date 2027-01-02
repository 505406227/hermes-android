package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Process
import androidx.core.content.edit
import app.hermes.android.gateway.ModelRelay
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import app.hermes.android.gateway.ProviderVault
import app.hermes.android.runtime.contract.RuntimeHostEntry
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeOperation
import app.hermes.android.runtime.contract.RuntimeStartConfig
import app.hermes.android.runtime.contract.RuntimeStartProfile
import app.hermes.android.runtime.contract.SigningCertPin
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.Closeable
import java.io.File
import java.io.StringReader
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory

/** Package presence and same-key signature trust status for `:runtime`. */
internal data class StandaloneRuntimePackageStatus(
    val installed: Boolean,
    val signatureTrusted: Boolean,
)

/** Non-secret preferences backing opt-in, scoped device ID, and generation watermark. */
internal interface StandaloneRuntimePreferenceStore {
    fun optIn(): Boolean

    fun setOptIn(enabled: Boolean)

    fun deviceId(): String

    fun minGeneration(): Long

    fun recordMinGeneration(generation: Long)
}

/** `:app`-side loopback relay handle kept strictly behind `:app`'s UID boundary. */
internal interface StandaloneRuntimeRelayHandle : Closeable {
    val providerId: String
    val label: String
    val port: Int
    val grant: String
    val model: String
    val apiMode: String

    override fun close()
}

internal class ModelRelayHandle(
    private val relay: ModelRelay,
    provider: Provider,
) : StandaloneRuntimeRelayHandle {
    override val providerId: String = provider.id
    override val label: String = sanitizeStandaloneProfileLabel(provider.label)
    override val port: Int get() = relay.port
    override val grant: String get() = relay.grant
    override val model: String = provider.model
    override val apiMode: String = provider.apiMode

    override fun close() {
        relay.close()
    }
}

internal class SharedPreferencesStandaloneRuntimePrefs(
    private val prefs: SharedPreferences,
) : StandaloneRuntimePreferenceStore {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    override fun optIn(): Boolean = prefs.getBoolean(KEY_OPT_IN, false)

    override fun setOptIn(enabled: Boolean) {
        prefs.edit(commit = true) { putBoolean(KEY_OPT_IN, enabled) }
    }

    @Synchronized
    override fun deviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)?.takeIf(StandaloneRuntimeProtocol::isValidIdentifier)
        if (existing != null) return existing
        val generated = UUID.randomUUID().toString().replace("-", "")
        prefs.edit(commit = true) { putString(KEY_DEVICE_ID, generated) }
        return generated
    }

    override fun minGeneration(): Long = prefs.getLong(KEY_MIN_GENERATION, 0L).coerceAtLeast(0L)

    @Synchronized
    override fun recordMinGeneration(generation: Long) {
        val current = minGeneration()
        if (generation > current) {
            prefs.edit(commit = true) { putLong(KEY_MIN_GENERATION, generation) }
        }
    }

    companion object {
        const val PREFS_NAME = "standalone_runtime_prefs"
        const val KEY_OPT_IN = "opt_in"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_MIN_GENERATION = "min_generation"
    }
}

internal object DefaultStandaloneRuntimePackageInspector {
    fun inspect(
        context: Context,
        runtimePackage: String,
        pinnedRuntimeCertDigests: String = "",
    ): StandaloneRuntimePackageStatus {
        val appContext = context.applicationContext
        val pm = appContext.packageManager
        try {
            pm.getPackageInfo(runtimePackage, PackageManager.PackageInfoFlags.of(0L))
        } catch (_: PackageManager.NameNotFoundException) {
            return StandaloneRuntimePackageStatus(installed = false, signatureTrusted = false)
        } catch (_: SecurityException) {
            return StandaloneRuntimePackageStatus(installed = true, signatureTrusted = false)
        } catch (_: RuntimeException) {
            return StandaloneRuntimePackageStatus(installed = true, signatureTrusted = false)
        }
        val trusted =
            try {
                val component = ComponentName(runtimePackage, StandaloneRuntimeProtocol.SERVICE_CLASS)
                val serviceInfo = pm.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0L))
                val appInfo = serviceInfo.applicationInfo ?: return StandaloneRuntimePackageStatus(true, false)
                if (appInfo.uid <= 0 || appInfo.uid == Process.myUid()) {
                    false
                } else {
                    val pinned = resolvePinnedRuntimeCertDigests(appContext, pinnedRuntimeCertDigests)
                    val runtimeDigests = currentSignerDigestsForPackage(appContext, runtimePackage)
                    pinned.isNotEmpty() &&
                        runtimeDigests.isNotEmpty() &&
                        runtimeDigests.all { digest ->
                            SigningCertPin.matchesAnyPinnedCert(setOf(digest), pinned)
                        }
                }
            } catch (_: PackageManager.NameNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: RuntimeException) {
                false
            }
        return StandaloneRuntimePackageStatus(installed = true, signatureTrusted = trusted)
    }
}

/**
 * Production host for the opt-in dual-UID standalone runtime APK.
 *
 * Keeps real provider API keys inside `:app` behind [ModelRelay], never reads or copies
 * `noBackupFilesDir/hermes-home` into `:runtime`, never persists grants or tickets, and always
 * executes `TX_STOP` off the calling UI thread.
 */
internal class StandaloneRuntimeSessionHost(
    private val runtimePackage: String = defaultRuntimePackage(),
    private val clientFactory: (Context, String) -> StandaloneRuntimeClientHandle = { ctx, pkg ->
        StandaloneRuntimeClient(ctx, runtimePackage = pkg)
    },
    private val providersReader: (Context) -> List<Provider> = ::readProvidersFresh,
    private val relayFactory: (Provider) -> StandaloneRuntimeRelayHandle = { provider ->
        ModelRelayHandle(ModelRelay(provider), provider)
    },
    private val packageInspector: (Context, String) -> StandaloneRuntimePackageStatus = { ctx, pkg ->
        DefaultStandaloneRuntimePackageInspector.inspect(ctx, pkg)
    },
    private val prefsStoreFactory: (Context) -> StandaloneRuntimePreferenceStore = { ctx ->
        SharedPreferencesStandaloneRuntimePrefs(ctx)
    },
    private val stopExecutor: ExecutorService = defaultStopExecutor,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : StandaloneRuntimeLauncher {
    private class ActiveStandaloneSession(
        val client: StandaloneRuntimeClientHandle,
        val deviceId: String,
        val lastGrantGen: Long,
        @Volatile var binding: StandalonePhoneBinding? = null,
    )

    private val lifecycleLock = Any()
    private val startMutex = Mutex()
    private val optInGenerationCounter = AtomicLong(0L)
    private val activeSession = AtomicReference<ActiveStandaloneSession?>(null)
    private val inFlightStopCount = AtomicInteger(0)
    private val inFlightStops = ConcurrentHashMap.newKeySet<Future<*>>()

    override fun currentOptInGeneration(): Long = optInGenerationCounter.get()

    override fun status(context: Context): StandaloneRuntimeStatus {
        val prefs = prefsStoreFactory(context)
        val pkgStatus = packageInspector(context, runtimePackage)
        val providers = readProvidersSafely(context)
        val hasApiKey = providers.any { it.account == null }
        val oauthOnly = providers.isNotEmpty() && !hasApiKey
        val active = activeSession.get() != null || inFlightStopCount.get() > 0
        return StandaloneRuntimeStatus(
            packageInstalled = pkgStatus.installed,
            signatureTrusted = pkgStatus.signatureTrusted,
            optInEnabled = prefs.optIn(),
            active = active,
            hasApiKeyProvider = hasApiKey,
            oauthOnlyProviders = oauthOnly,
        )
    }

    override fun setOptIn(
        context: Context,
        enabled: Boolean,
    ) {
        val shouldStop =
            synchronized(lifecycleLock) {
                val prefs = prefsStoreFactory(context)
                val previous = prefs.optIn()
                prefs.setOptIn(enabled)
                if (previous != enabled || !enabled) {
                    optInGenerationCounter.incrementAndGet()
                }
                !enabled
            }
        if (shouldStop) {
            stopActive(context)
        }
    }

    private fun ensureOptInStillValid(
        prefs: StandaloneRuntimePreferenceStore,
        expectedOptInGeneration: Long,
    ) {
        synchronized(lifecycleLock) {
            if (!prefs.optIn()) {
                throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_NOT_OPTED_IN)
            }
            if (optInGenerationCounter.get() != expectedOptInGeneration) {
                throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_STALE_SESSION)
            }
        }
    }

    override suspend fun startAndOpenAccess(
        context: Context,
        expectedOptInGeneration: Long?,
        onPhase: (PhoneStartupPhase) -> Unit,
    ): PhoneAccess {
        val capturedOptInGen = expectedOptInGeneration ?: optInGenerationCounter.get()
        val initialPrefs = prefsStoreFactory(context)
        ensureOptInStillValid(initialPrefs, capturedOptInGen)
        return startMutex.withLock {
            val prefs = prefsStoreFactory(context)
            ensureOptInStillValid(prefs, capturedOptInGen)
            val pkgStatus = packageInspector(context, runtimePackage)
            if (!pkgStatus.installed) {
                throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_RUNTIME_NOT_INSTALLED)
            }
            if (!pkgStatus.signatureTrusted) {
                throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_SIGNATURE_UNTRUSTED)
            }
            val providers = readProvidersSafely(context)
            if (providers.isEmpty()) {
                throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_NO_API_KEY_PROVIDER)
            }
            val apiProfiles = providers.filter { it.account == null }.take(RuntimeStartConfig.MAX_PROFILES)
            if (apiProfiles.isEmpty()) {
                throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_OAUTH_ONLY_UNSUPPORTED)
            }

            if (activeSession.get() != null) {
                stopActive(context)
            }
            withContext(Dispatchers.IO) {
                awaitPendingStops()
            }

            val deviceId = prefs.deviceId()
            val createdRelays = mutableListOf<StandaloneRuntimeRelayHandle>()
            val relaysClosed = AtomicBoolean(false)

            fun closeRelaysOnce() {
                if (relaysClosed.compareAndSet(false, true)) {
                    createdRelays.toList().forEach { relay -> runCatching { relay.close() } }
                }
            }
            var client: StandaloneRuntimeClientHandle? = null
            var lastGrantGen = prefs.minGeneration()
            var ownershipTransferred = false
            var startPhaseEntered = false
            try {
                val startConfig =
                    withContext(Dispatchers.IO) {
                        apiProfiles.forEach { provider ->
                            // Strip embedded :hermes relay route so standalone never reuses its port or grant.
                            createdRelays.add(relayFactory(provider.copy(route = null)))
                        }
                        buildStartConfig(deviceId, createdRelays, apiProfiles)
                    }
                onPhase(PhoneStartupPhase.BIND)
                val createdClient = clientFactory(context, runtimePackage)
                client = createdClient
                val sessionGrant =
                    withContext(Dispatchers.IO) {
                        if (!createdClient.connect() || !createdClient.awaitConnected(CONNECT_TIMEOUT_MS)) {
                            throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_CONNECT_FAILED)
                        }
                        val liveGen =
                            createdClient.probeLiveMinGeneration(
                                grantFactory = { grantId, gen ->
                                    createGrant(
                                        grantId = grantId,
                                        deviceId = deviceId,
                                        generation = gen,
                                        allowedOps = listOf(RuntimeOperation.PING),
                                        ttlMs = PROBE_GRANT_TTL_MS,
                                    )
                                },
                                expectedUserId = DEFAULT_USER_ID,
                                expectedDeviceId = deviceId,
                                expectedBotScope = DEFAULT_BOT_SCOPE,
                                initialMinGeneration = prefs.minGeneration(),
                            )
                        prefs.recordMinGeneration(liveGen)
                        lastGrantGen = liveGen
                        createGrant(
                            grantId = nextGrantId("standalone-session"),
                            deviceId = deviceId,
                            generation = liveGen,
                            allowedOps = SESSION_OPS,
                            ttlMs = GRANT_TTL_MS,
                        )
                    }
                ensureOptInStillValid(prefs, capturedOptInGen)
                startPhaseEntered = true
                onPhase(PhoneStartupPhase.START)
                val start =
                    withTimeout(START_TIMEOUT_MS) {
                        withContext(Dispatchers.IO) {
                            createdClient.startGateway(
                                grant = sessionGrant,
                                expectedUserId = DEFAULT_USER_ID,
                                expectedDeviceId = deviceId,
                                expectedBotScope = DEFAULT_BOT_SCOPE,
                                startConfig = startConfig,
                            )
                        }
                    }
                if (!PhoneProtocol.instance.matches(start.home)) {
                    throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_START_FAILED)
                }
                val session =
                    ActiveStandaloneSession(
                        client = createdClient,
                        deviceId = deviceId,
                        lastGrantGen = sessionGrant.revocationGeneration,
                    )
                val binding =
                    StandalonePhoneBinding(
                        bridge = createdClient,
                        grantProvider = { sessionGrant },
                        expectedUserId = DEFAULT_USER_ID,
                        expectedDeviceId = deviceId,
                        expectedBotScope = DEFAULT_BOT_SCOPE,
                        stopGrantProvider = {
                            createGrant(
                                grantId = nextGrantId("standalone-stop"),
                                deviceId = deviceId,
                                generation = maxOf(session.lastGrantGen, prefs.minGeneration()),
                                allowedOps = listOf(RuntimeOperation.STOP),
                                ttlMs = STOP_GRANT_TTL_MS,
                            )
                        },
                        startConfig = startConfig,
                        onCloseCleanup = {
                            synchronized(lifecycleLock) {
                                activeSession.compareAndSet(session, null)
                            }
                            closeRelaysOnce()
                        },
                    )
                session.binding = binding
                currentCoroutineContext().ensureActive()
                synchronized(lifecycleLock) {
                    if (!prefs.optIn()) {
                        throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_NOT_OPTED_IN)
                    }
                    if (optInGenerationCounter.get() != capturedOptInGen) {
                        throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_STALE_SESSION)
                    }
                    activeSession.set(session)
                }
                ownershipTransferred = true
                PhoneAccess(start.home, start.port, binding)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: StandaloneRuntimeStartFailure) {
                throw failure
            } catch (error: Throwable) {
                val reason =
                    if (startPhaseEntered) {
                        StandaloneRuntimeStartFailure.REASON_START_FAILED
                    } else {
                        StandaloneRuntimeStartFailure.REASON_CONNECT_FAILED
                    }
                throw StandaloneRuntimeStartFailure(reason, error)
            } finally {
                if (!ownershipTransferred) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        if (startPhaseEntered && client != null) {
                            stopClientAndRecordMinGen(client, deviceId, lastGrantGen, prefs)
                        }
                        closeRelaysOnce()
                        client?.let { created -> runCatching { created.close() } }
                    }
                }
            }
        }
    }

    override fun stopActive(context: Context) {
        val session =
            synchronized(lifecycleLock) {
                activeSession.getAndSet(null)?.also { inFlightStopCount.incrementAndGet() }
            } ?: return
        stopSessionAsync(context, session)
    }

    override fun stopSessionForAccess(
        context: Context,
        access: PhoneAccess,
    ) {
        var shouldSendStop = false
        val matched =
            synchronized(lifecycleLock) {
                val current = activeSession.get()
                if (current != null && current.binding === access.binding && activeSession.compareAndSet(current, null)) {
                    inFlightStopCount.incrementAndGet()
                    current
                } else {
                    shouldSendStop = current == null && inFlightStopCount.get() == 0
                    null
                }
            }
        if (matched != null) {
            stopSessionAsync(context, matched)
            return
        }
        // Superseded or never committed: never send TX_STOP if another session is active or stopping.
        val standaloneBinding = access.binding as? StandalonePhoneBinding
        standaloneBinding?.markClosingForStop()
        val prefs = prefsStoreFactory(context)
        val futureRef = AtomicReference<Future<*>?>()
        val submitted =
            try {
                stopExecutor.submit {
                    try {
                        val stillSafeToStop =
                            shouldSendStop &&
                                synchronized(lifecycleLock) {
                                    activeSession.get() == null && inFlightStopCount.get() == 0
                                }
                        if (stillSafeToStop) {
                            standaloneBinding?.stopBridgeBlocking()?.let { resp ->
                                prefs.recordMinGeneration(resp.minGeneration)
                            }
                        }
                    } finally {
                        runCatching { access.release() }
                        futureRef.get()?.let(inFlightStops::remove)
                    }
                }
            } catch (rejected: RuntimeException) {
                runCatching { access.release() }
                throw rejected
            }
        futureRef.set(submitted)
        if (!submitted.isDone) {
            inFlightStops.add(submitted)
            if (submitted.isDone) {
                inFlightStops.remove(submitted)
            }
        }
    }

    private fun stopSessionAsync(
        context: Context,
        session: ActiveStandaloneSession,
    ) {
        session.binding?.markClosingForStop()
        val prefs = prefsStoreFactory(context)
        val futureRef = AtomicReference<Future<*>?>()
        val submitted =
            try {
                stopExecutor.submit {
                    try {
                        stopClientAndRecordMinGen(session.client, session.deviceId, session.lastGrantGen, prefs)
                    } finally {
                        session.binding?.runOnCloseCleanupOnce()
                        runCatching { session.client.close() }
                        futureRef.get()?.let(inFlightStops::remove)
                        inFlightStopCount.decrementAndGet()
                    }
                }
            } catch (rejected: RuntimeException) {
                session.binding?.runOnCloseCleanupOnce()
                runCatching { session.client.close() }
                inFlightStopCount.decrementAndGet()
                throw rejected
            }
        futureRef.set(submitted)
        if (!submitted.isDone) {
            inFlightStops.add(submitted)
            if (submitted.isDone) {
                inFlightStops.remove(submitted)
            }
        }
    }

    internal fun awaitPendingStops(timeoutMs: Long = STOP_WAIT_TIMEOUT_MS) {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        while (true) {
            val snapshot = inFlightStops.toList()
            if (snapshot.isEmpty()) break
            for (future in snapshot) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) return
                runCatching { future.get(remainingNs, TimeUnit.NANOSECONDS) }
                inFlightStops.remove(future)
            }
        }
    }

    private fun stopClientAndRecordMinGen(
        client: StandaloneRuntimeClientHandle,
        deviceId: String,
        lastGrantGen: Long,
        prefs: StandaloneRuntimePreferenceStore,
    ) {
        val stopGrant =
            createGrant(
                grantId = nextGrantId("standalone-stop"),
                deviceId = deviceId,
                generation = maxOf(lastGrantGen, prefs.minGeneration()),
                allowedOps = listOf(RuntimeOperation.STOP),
                ttlMs = STOP_GRANT_TTL_MS,
            )
        val stopResp =
            runCatching {
                client.stop(
                    grant = stopGrant,
                    expectedUserId = DEFAULT_USER_ID,
                    expectedDeviceId = deviceId,
                    expectedBotScope = DEFAULT_BOT_SCOPE,
                )
            }.getOrNull()
        if (stopResp != null) {
            prefs.recordMinGeneration(stopResp.minGeneration)
        }
    }

    private fun readProvidersSafely(context: Context): List<Provider> =
        try {
            providersReader(context)
        } catch (_: Exception) {
            emptyList()
        }

    private fun buildStartConfig(
        deviceId: String,
        relays: List<StandaloneRuntimeRelayHandle>,
        providers: List<Provider>,
    ): RuntimeStartConfig {
        val primary = relays.first()
        val profiles =
            relays.map { relay ->
                RuntimeStartProfile(
                    id = relay.providerId,
                    label = sanitizeStandaloneProfileLabel(relay.label),
                    host = RuntimeStartConfig.LOOPBACK_HOST,
                    port = relay.port,
                    grant = relay.grant,
                    model = relay.model,
                    apiMode = relay.apiMode,
                )
            }
        val zone =
            TimeZone
                .getDefault()
                .id
                .takeIf { it.isNotEmpty() && !it.startsWith('/') && ZONE_PATTERN.matches(it) }
                ?: "UTC"
        val config =
            RuntimeStartConfig(
                port = primary.port,
                grant = primary.grant,
                exportOwner = phoneTextDigest("standalone:$deviceId"),
                profiles = profiles,
                zone = zone,
                login = null,
                model = primary.model,
                apiMode = primary.apiMode,
                applyModel = true,
                hosts = listOf(RuntimeHostEntry(host = "localhost", ip = RuntimeStartConfig.LOOPBACK_HOST)),
            )
        val encoded = config.toJsonString()
        check(providers.none { it.key.isNotEmpty() && encoded.contains(it.key) }) {
            "Provider secret must not enter standalone runtime config"
        }
        return config
    }

    private fun createGrant(
        grantId: String,
        deviceId: String,
        generation: Long,
        allowedOps: Collection<RuntimeOperation>,
        ttlMs: Long,
    ): RuntimeIpcGrant =
        RuntimeIpcGrant.create(
            grantId = grantId,
            userId = DEFAULT_USER_ID,
            deviceId = deviceId,
            botScope = DEFAULT_BOT_SCOPE,
            allowedOps = allowedOps,
            expiresAtEpochMs = nowMs() + ttlMs,
            revocationGeneration = generation,
        )

    private fun nextGrantId(prefix: String): String = "$prefix-${UUID.randomUUID().toString().replace("-", "").take(16)}"

    companion object {
        const val DEFAULT_USER_ID = "standalone-local"
        const val DEFAULT_BOT_SCOPE = "default"
        private const val PROBE_GRANT_TTL_MS = 60_000L
        private const val STOP_GRANT_TTL_MS = 60_000L
        private const val GRANT_TTL_MS = 3_600_000L
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val START_TIMEOUT_MS = 300_000L
        private const val STOP_WAIT_TIMEOUT_MS = 15_000L
        private val ZONE_PATTERN = Regex("[a-zA-Z0-9+_/-]{1,64}")
        private val SESSION_OPS =
            listOf(
                RuntimeOperation.GATEWAY_STATS,
                RuntimeOperation.ISSUE_TICKET,
                RuntimeOperation.PING,
                RuntimeOperation.REVOKE_GRANT,
                RuntimeOperation.START_GATEWAY,
                RuntimeOperation.STOP,
            )
        private val defaultStopExecutor: ExecutorService =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "standalone-rt-stop").apply { isDaemon = true }
            }

        val shared: StandaloneRuntimeSessionHost by lazy { StandaloneRuntimeSessionHost() }

        fun defaultRuntimePackage(): String =
            if (BuildConfig.DEBUG) {
                StandaloneRuntimeProtocol.DEBUG_RUNTIME_PACKAGE
            } else {
                StandaloneRuntimeProtocol.RUNTIME_PACKAGE
            }
    }
}

private const val MAX_GATEWAY_PREFS_XML_BYTES = 512 * 1024

/**
 * Parses Android `shared_prefs` XML files safely on both device and JVM without touching the cached
 * in-process [SharedPreferences] instance, rejecting external entities and oversized files.
 */
internal fun parseSharedPrefsXml(file: File): Map<String, Any?> {
    if (!file.isFile || file.length() <= 0L || file.length() > MAX_GATEWAY_PREFS_XML_BYTES) {
        return emptyMap()
    }
    val values = linkedMapOf<String, Any?>()
    val factory = SAXParserFactory.newInstance()
    factory.isNamespaceAware = false
    factory.isValidating = false
    factory.isXIncludeAware = false
    runCatching { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
    runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
    runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
    runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    val parser = factory.newSAXParser()
    val handler =
        object : DefaultHandler() {
            private var currentStringKey: String? = null
            private val stringBuf = StringBuilder()

            override fun resolveEntity(
                publicId: String?,
                systemId: String?,
            ): InputSource = InputSource(StringReader(""))

            override fun startElement(
                uri: String?,
                localName: String?,
                qName: String?,
                attributes: Attributes,
            ) {
                val tag = if (!localName.isNullOrEmpty()) localName else qName.orEmpty()
                val name = attributes.getValue("name") ?: return
                when (tag) {
                    "string" -> {
                        currentStringKey = name
                        stringBuf.setLength(0)
                    }
                    "boolean" -> {
                        attributes.getValue("value")?.toBooleanStrictOrNull()?.let { values[name] = it }
                    }
                }
            }

            override fun characters(
                ch: CharArray,
                start: Int,
                length: Int,
            ) {
                if (currentStringKey != null) {
                    stringBuf.append(ch, start, length)
                }
            }

            override fun endElement(
                uri: String?,
                localName: String?,
                qName: String?,
            ) {
                val tag = if (!localName.isNullOrEmpty()) localName else qName.orEmpty()
                if (tag == "string" && currentStringKey != null) {
                    values[requireNotNull(currentStringKey)] = stringBuf.toString()
                    currentStringKey = null
                    stringBuf.setLength(0)
                }
            }
        }
    file.inputStream().buffered().use { input ->
        parser.parse(input, handler)
    }
    return values
}

private class ReadOnlyMapSharedPreferences(
    private val values: Map<String, Any?>,
) : SharedPreferences {
    override fun getAll(): MutableMap<String, *> = values.toMutableMap()

    override fun getString(
        key: String?,
        defValue: String?,
    ): String? = (values[key] as? String) ?: defValue

    override fun getStringSet(
        key: String?,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? = defValues

    override fun getInt(
        key: String?,
        defValue: Int,
    ): Int = (values[key] as? Int) ?: defValue

    override fun getLong(
        key: String?,
        defValue: Long,
    ): Long = (values[key] as? Long) ?: defValue

    override fun getFloat(
        key: String?,
        defValue: Float,
    ): Float = (values[key] as? Float) ?: defValue

    override fun getBoolean(
        key: String?,
        defValue: Boolean,
    ): Boolean = (values[key] as? Boolean) ?: defValue

    override fun contains(key: String?): Boolean = values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException("read-only")

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit
}

/**
 * Reads saved providers written by the separate `:hermes` process directly from disk so `:app`
 * never sees stale cached [SharedPreferences] or creates a random `home` inside `:app`.
 */
internal fun readProvidersFresh(context: Context): List<Provider> {
    val xmlFile = File(context.dataDir, "shared_prefs/gateway.xml")
    if (!xmlFile.isFile) return emptyList()
    val entries =
        try {
            parseSharedPrefsXml(xmlFile)
        } catch (_: Exception) {
            return emptyList()
        }
    val home = entries["home"] as? String ?: return emptyList()
    if (!PhoneProtocol.instance.matches(home)) return emptyList()
    val legacyConfig = File(context.noBackupFilesDir, "hermes-home/.hermes/config.yaml")
    return when {
        entries.containsKey("providers") || entries.containsKey("provider") ->
            ProviderVault(prefs = ReadOnlyMapSharedPreferences(entries), legacyConfig = legacyConfig).readReadOnly()
        else -> emptyList()
    }
}

private fun sanitizeStandaloneProfileLabel(raw: String): String {
    val cleaned =
        raw
            .replace("://", " ")
            .filter { ch -> ch.code >= 32 && ch.code !in 127..159 }
            .trim()
    val out = StringBuilder(cleaned.length)
    var index = 0
    while (index < cleaned.length) {
        val ch = cleaned[index]
        if (ch.isHighSurrogate()) {
            if (index + 1 < cleaned.length && cleaned[index + 1].isLowSurrogate()) {
                out.append(ch)
                out.append(cleaned[index + 1])
                index += 2
            } else {
                index += 1
            }
        } else if (ch.isLowSurrogate()) {
            index += 1
        } else {
            out.append(ch)
            index += 1
        }
    }
    return out
        .toString()
        .take(80)
        .trim()
        .ifEmpty { "Provider" }
}
