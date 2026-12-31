package app.hermes.android

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID

/**
 * Out-of-process cold-start fixture helper invoked in separate `am instrument` processes:
 * 1. `seedOfflineAccount` persists a deterministic offline synthetic `.invalid` HTTPS account
 *    plus one cached session/message and saves prior shared preferences in a local marker file.
 * 2. `clearOfflineAccount` removes the synthetic account artifacts, restores saved preferences
 *    (including `phone_entry` baseline for clean isolated AVDs) from the marker file when present,
 *    and deletes the marker idempotently.
 */
@RunWith(AndroidJUnit4::class)
class ColdStartSeedHelperTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private suspend fun LocalSessionSearch.checkSeedPreview(previewKey: String) {
        val row = directoryPreview().singleOrNull { it.storedSessionId == previewKey }
        check(row != null && row.sessionId == previewKey && row.aliases == setOf(previewKey)) {
            "Directory preview does not match the seeded Bot and session"
        }
    }

    private fun clearSeedSearch(storage: AccountStorageScope) {
        val name = storage.searchDatabaseName
        val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        val owners = prefs.getStringSet(KEY_CLEARED_OWNERS, null).orEmpty() + listOfNotNull(prefs.getString(KEY_OWNER, null))
        val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        check(owners.all(uuid::matches)) { "Invalid synthetic search owner" }
        for (database in owners.map { "$name.$it.db" } + name) {
            context.deleteDatabase(database)
            check(listOf("", "-wal", "-shm", "-journal").none { context.getDatabasePath(database + it).exists() }) {
                "Failed to delete synthetic search database"
            }
        }
        // Access keeps this preferences instance for the process lifetime. Retire only the fixture's pointers.
        val edit = prefs.edit().remove(KEY_OWNER).remove(KEY_CLEARED_OWNERS)
        check(edit.commit()) { "Failed to clear synthetic search owners" }
    }

    private fun runCleanupStep(
        errors: MutableList<Throwable>,
        label: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (failure: Throwable) {
            Log.w(TAG, "Cleanup step failed: $label", failure)
            errors += failure
        }
    }

    private fun finalizeCleanup(cleanupErrors: List<Throwable>) {
        if (cleanupErrors.isNotEmpty()) {
            val first = cleanupErrors.first()
            cleanupErrors.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    private fun requireExplicitColdStartFixture() {
        Assume.assumeTrue(
            "ColdStartSeedHelperTest requires isolated debug emulator with -e coldStartSeed true",
            context.packageName.endsWith(".debug") &&
                Build.HARDWARE in setOf("goldfish", "ranchu") &&
                InstrumentationRegistry.getArguments().getString("coldStartSeed") == "true",
        )
    }

    @Test
    fun seedOfflineAccount() {
        requireExplicitColdStartFixture()
        // Restore and purge any leftover state from an interrupted run before capturing baselines.
        clearOfflineAccount()

        val origin = ORIGIN.toHttpUrl()
        val server = DashboardServer(origin)
        val identity = NativeAccountIdentity(USER_ID, PROVIDER)
        val storage = AccountStorageScope.forAccount(origin, identity)
        val cache = BotProfileCache(context, storage.key)
        val search = LocalSessionSearch(context, storage.searchDatabaseName)
        val serverPrefs = context.getSharedPreferences(PREFS_DASHBOARD_SERVERS, Context.MODE_PRIVATE)
        val introPrefs = context.getSharedPreferences(ProjectIntroduction.PREFS_NAME, Context.MODE_PRIVATE)
        val phonePrefs = context.getSharedPreferences(PREFS_PHONE_ENTRY, Context.MODE_PRIVATE)
        val markerPrefs = context.getSharedPreferences(MARKER_PREFS, Context.MODE_PRIVATE)
        val credentialStore = KeystoreNativeCredentialStore(context, origin.toString())
        val serverStore = DashboardServerStore(context)

        val prevServers = serverPrefs.getString(KEY_SERVERS, null)
        val prevActive = serverPrefs.getString(KEY_ACTIVE, null)
        val prevConfirmedHttp = serverPrefs.getString(KEY_CONFIRMED_HTTP, null)
        val hasPrevContinued = introPrefs.contains(ProjectIntroduction.KEY_CONTINUED)
        val prevContinued = introPrefs.getBoolean(ProjectIntroduction.KEY_CONTINUED, false)
        val hasPrevPhoneActive = phonePrefs.contains(KEY_ACTIVE)
        val prevPhoneActive = phonePrefs.getString(KEY_ACTIVE, null)
        val hasPrevSetupLocal = phonePrefs.contains(KEY_SETUP_LOCAL)
        val prevSetupLocal = phonePrefs.getBoolean(KEY_SETUP_LOCAL, false)

        check(
            markerPrefs
                .edit()
                .putBoolean(KEY_MARKER_PRESENT, true)
                .putBoolean(KEY_HAS_PREV_SERVERS, prevServers != null)
                .apply {
                    if (prevServers != null) putString(KEY_PREV_SERVERS, prevServers) else remove(KEY_PREV_SERVERS)
                }.putBoolean(KEY_HAS_PREV_ACTIVE, prevActive != null)
                .apply {
                    if (prevActive != null) putString(KEY_PREV_ACTIVE, prevActive) else remove(KEY_PREV_ACTIVE)
                }.putBoolean(KEY_HAS_PREV_CONFIRMED_HTTP, prevConfirmedHttp != null)
                .apply {
                    if (prevConfirmedHttp != null) {
                        putString(KEY_PREV_CONFIRMED_HTTP, prevConfirmedHttp)
                    } else {
                        remove(KEY_PREV_CONFIRMED_HTTP)
                    }
                }.putBoolean(KEY_HAS_PREV_CONTINUED, hasPrevContinued)
                .putBoolean(KEY_PREV_CONTINUED, prevContinued)
                .putBoolean(KEY_HAS_PREV_PHONE_ACTIVE, hasPrevPhoneActive && prevPhoneActive != null)
                .apply {
                    if (hasPrevPhoneActive && prevPhoneActive != null) {
                        putString(KEY_PREV_PHONE_ACTIVE, prevPhoneActive)
                    } else {
                        remove(KEY_PREV_PHONE_ACTIVE)
                    }
                }.putBoolean(KEY_HAS_PREV_SETUP_LOCAL, hasPrevSetupLocal)
                .putBoolean(KEY_PREV_SETUP_LOCAL, prevSetupLocal)
                .commit(),
        ) { "Failed to persist cold-start seed marker" }

        try {
            check(
                introPrefs
                    .edit()
                    .putBoolean(ProjectIntroduction.KEY_CONTINUED, true)
                    .commit(),
            ) { "Failed to commit project_introduction prefs" }
            check(
                storage
                    .chatPreferences(context)
                    .edit()
                    .putBoolean(KEY_DEFER_LEGACY_CLAIM, true)
                    .commit(),
            ) { "Failed to commit deferred legacy claim flag" }
            cache.saveDirectory(NativeProfileDirectory(DEFAULT_PROFILE, listOf(DEFAULT_PROFILE)))
            val previewKey = profileSessionKey(DEFAULT_PROFILE, SESSION_ID)
            val nowMs = System.currentTimeMillis()
            runBlocking {
                search.recordDirectory(
                    entries =
                        listOf(
                            DirectorySession(
                                sessionId = previewKey,
                                aliases = setOf(previewKey),
                                title = "Synthetic Cold Start Session",
                                startedAt = nowMs - 60_000L,
                                running = false,
                                lastActiveAt = nowMs,
                                storedSessionId = previewKey,
                                lineageRootId = previewKey,
                                messageCount = 1,
                            ),
                        ),
                    snapshot = true,
                )
                search.checkSeedPreview(previewKey)
                val read = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages = listOf(SessionMessage("assistant", CACHED_REPLY, serverId = 1L)),
                    latestPageHasMore = false,
                    read = read,
                )
            }
            credentialStore.write(
                NativeCredentials(
                    accessToken = SYNTHETIC_ACCESS_TOKEN,
                    refreshToken = SYNTHETIC_REFRESH_TOKEN,
                    expiresAtSeconds = (System.currentTimeMillis() / 1000L) + 86_400L,
                    userId = identity.userId,
                    provider = identity.provider,
                    loginId = LOGIN_ID,
                ),
            )
            serverStore.select(server)
            // DashboardServerStore.select() uses apply(); commit synchronously before process exit.
            val savedServers = serverPrefs.getString(KEY_SERVERS, null)
            val savedActive = serverPrefs.getString(KEY_ACTIVE, null)
            val savedConfirmedHttp = serverPrefs.getString(KEY_CONFIRMED_HTTP, null)
            check(
                serverPrefs
                    .edit()
                    .apply {
                        if (savedServers != null) putString(KEY_SERVERS, savedServers) else remove(KEY_SERVERS)
                        if (savedActive != null) putString(KEY_ACTIVE, savedActive) else remove(KEY_ACTIVE)
                        if (savedConfirmedHttp != null) {
                            putString(KEY_CONFIRMED_HTTP, savedConfirmedHttp)
                        } else {
                            remove(KEY_CONFIRMED_HTTP)
                        }
                    }.commit(),
            ) { "Failed to commit dashboard_servers prefs" }
            Log.i(
                TAG,
                JSONObject()
                    .put("action", "seed")
                    .put("origin", ORIGIN)
                    .put("ok", true)
                    .toString(),
            )
        } catch (failure: Throwable) {
            runCatching { clearOfflineAccount() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    @Test
    fun clearOfflineAccount() {
        requireExplicitColdStartFixture()
        val origin = ORIGIN.toHttpUrl()
        val server = DashboardServer(origin)
        val identity = NativeAccountIdentity(USER_ID, PROVIDER)
        val storage = AccountStorageScope.forAccount(origin, identity)
        val profileAccountUuid = UUID.nameUUIDFromBytes(storage.key.trimEnd('/').toByteArray(Charsets.UTF_8))
        val storageKeyUuid = UUID.nameUUIDFromBytes(storage.key.encodeToByteArray())
        val cache = BotProfileCache(context, storage.key)
        val serverPrefs = context.getSharedPreferences(PREFS_DASHBOARD_SERVERS, Context.MODE_PRIVATE)
        val introPrefs = context.getSharedPreferences(ProjectIntroduction.PREFS_NAME, Context.MODE_PRIVATE)
        val phonePrefs = context.getSharedPreferences(PREFS_PHONE_ENTRY, Context.MODE_PRIVATE)
        val spacesPrefs = context.getSharedPreferences(PREFS_LOCAL_SPACES, Context.MODE_PRIVATE)
        val markerPrefs = context.getSharedPreferences(MARKER_PREFS, Context.MODE_PRIVATE)
        val credentialStore = KeystoreNativeCredentialStore(context, origin.toString())
        val serverStore = DashboardServerStore(context)

        val hasMarker = markerPrefs.getBoolean(KEY_MARKER_PRESENT, false)
        val hasPrevServers = markerPrefs.getBoolean(KEY_HAS_PREV_SERVERS, false)
        val prevServers = if (hasPrevServers) markerPrefs.getString(KEY_PREV_SERVERS, null) else null
        val hasPrevActive = markerPrefs.getBoolean(KEY_HAS_PREV_ACTIVE, false)
        val prevActive = if (hasPrevActive) markerPrefs.getString(KEY_PREV_ACTIVE, null) else null
        val hasPrevConfirmedHttp = markerPrefs.getBoolean(KEY_HAS_PREV_CONFIRMED_HTTP, false)
        val prevConfirmedHttp = if (hasPrevConfirmedHttp) markerPrefs.getString(KEY_PREV_CONFIRMED_HTTP, null) else null
        val hasPrevContinued = markerPrefs.getBoolean(KEY_HAS_PREV_CONTINUED, false)
        val prevContinued = markerPrefs.getBoolean(KEY_PREV_CONTINUED, false)
        val hasPrevPhoneActive = markerPrefs.getBoolean(KEY_HAS_PREV_PHONE_ACTIVE, false)
        val prevPhoneActive = if (hasPrevPhoneActive) markerPrefs.getString(KEY_PREV_PHONE_ACTIVE, null) else null
        val hasPrevSetupLocal = markerPrefs.getBoolean(KEY_HAS_PREV_SETUP_LOCAL, false)
        val prevSetupLocal = markerPrefs.getBoolean(KEY_PREV_SETUP_LOCAL, false)

        val cleanupErrors = mutableListOf<Throwable>()
        runCleanupStep(cleanupErrors, "clear credentialStore") {
            credentialStore.write(null)
        }
        runCleanupStep(cleanupErrors, "remove synthetic server") {
            serverStore.remove(server)
        }
        if (hasMarker) {
            runCleanupStep(cleanupErrors, "restore dashboard_servers prefs") {
                check(
                    serverPrefs
                        .edit()
                        .apply {
                            if (prevServers != null) putString(KEY_SERVERS, prevServers) else remove(KEY_SERVERS)
                            if (prevActive != null) putString(KEY_ACTIVE, prevActive) else remove(KEY_ACTIVE)
                            if (prevConfirmedHttp != null) {
                                putString(KEY_CONFIRMED_HTTP, prevConfirmedHttp)
                            } else {
                                remove(KEY_CONFIRMED_HTTP)
                            }
                        }.commit(),
                ) { "Failed to restore dashboard_servers prefs" }
            }
            runCleanupStep(cleanupErrors, "restore project_introduction prefs") {
                check(
                    introPrefs
                        .edit()
                        .apply {
                            if (hasPrevContinued) {
                                putBoolean(ProjectIntroduction.KEY_CONTINUED, prevContinued)
                            } else {
                                remove(ProjectIntroduction.KEY_CONTINUED)
                            }
                        }.commit(),
                ) { "Failed to restore project_introduction prefs" }
            }
            runCleanupStep(cleanupErrors, "restore phone_entry prefs") {
                check(
                    phonePrefs
                        .edit()
                        .apply {
                            if (hasPrevPhoneActive && prevPhoneActive != null) {
                                putString(KEY_ACTIVE, prevPhoneActive)
                            } else {
                                remove(KEY_ACTIVE)
                            }
                            if (hasPrevSetupLocal) {
                                putBoolean(KEY_SETUP_LOCAL, prevSetupLocal)
                            } else {
                                remove(KEY_SETUP_LOCAL)
                            }
                        }.commit(),
                ) { "Failed to restore phone_entry prefs" }
            }
        }
        runCleanupStep(cleanupErrors, "remove mo_dashboard_local_spaces entry") {
            check(
                spacesPrefs
                    .edit()
                    .remove(storage.identity)
                    .commit(),
            ) { "Failed to remove mo_dashboard_local_spaces entry" }
        }
        runCleanupStep(cleanupErrors, "clear BotProfileCache") {
            cache.forgetDirectory(denied = false)
            cache.clear()
        }
        runCleanupStep(cleanupErrors, "delete synthetic SharedPreferences") {
            context.deleteSharedPreferences(storage.chatFile)
            context.deleteSharedPreferences(storage.avatarFile)
            context.deleteSharedPreferences("mo.bot-profiles.$profileAccountUuid")
            for (feature in ACCOUNT_CLEANUP_FEATURES) {
                context.deleteSharedPreferences(accountPreferenceName(feature, storageKeyUuid))
            }
        }
        runCleanupStep(cleanupErrors, "delete synthetic LocalSessionSearch artifacts") {
            clearSeedSearch(storage)
        }
        runCleanupStep(cleanupErrors, "delete synthetic filesDir artifacts") {
            File(context.filesDir, "bot-avatars/$profileAccountUuid").deleteRecursively()
            File(context.filesDir, "delivery-evidence/${phoneTextDigest(storage.key)}").deleteRecursively()
        }
        if (cleanupErrors.isEmpty()) {
            runCleanupStep(cleanupErrors, "delete cold-start seed marker") {
                context.deleteSharedPreferences(MARKER_PREFS)
            }
        }
        finalizeCleanup(cleanupErrors)
        Log.i(
            TAG,
            JSONObject()
                .put("action", "clear")
                .put("origin", ORIGIN)
                .put("ok", true)
                .toString(),
        )
    }

    @Test
    fun seedLoopbackAccount() {
        requireExplicitColdStartFixture()
        val args = InstrumentationRegistry.getArguments()
        val portRaw = args.getString("loopbackPort").orEmpty()
        val port =
            portRaw.toIntOrNull()?.takeIf { portRaw == it.toString() && it in MIN_LOOPBACK_PORT..65535 }
                ?: error("Invalid or missing loopbackPort argument")
        val certB64 = args.getString("loopbackCertB64").orEmpty()
        require(certB64.isNotEmpty() && certB64.length <= MAX_LOOPBACK_CERT_B64_CHARS) {
            "Invalid or missing loopbackCertB64 argument"
        }
        val certBytes = Base64.getDecoder().decode(certB64)
        require(certBytes.size in 1..MAX_LOOPBACK_CERT_BYTES) {
            "Decoded loopback certificate size out of bounds"
        }
        val pemText = certBytes.toString(Charsets.UTF_8).trim()
        require(pemText.startsWith(PEM_HEADER) && pemText.endsWith(PEM_FOOTER)) {
            "Loopback certificate must be PEM encoded"
        }
        val certs =
            CertificateFactory
                .getInstance("X.509")
                .generateCertificates(ByteArrayInputStream(certBytes))
        require(certs.size == 1 && certs.first() is X509Certificate) {
            "Loopback certificate bundle must contain exactly one X.509 certificate"
        }
        val token = args.getString("loopbackToken").orEmpty()
        require(
            token.length in MIN_LOOPBACK_TOKEN_LEN..MAX_LOOPBACK_TOKEN_LEN &&
                token.none { it.isWhitespace() || it.isISOControl() },
        ) { "Invalid or missing loopbackToken argument" }

        // Restore and purge any leftover loopback fixture state before capturing baselines.
        clearLoopbackAccount()

        val originString = "https://127.0.0.1:$port/"
        val origin = originString.toHttpUrl()
        val server = DashboardServer(origin)
        val identity = NativeAccountIdentity(LOOPBACK_USER_ID, PROVIDER)
        val storage = AccountStorageScope.forAccount(origin, identity)
        val cache = BotProfileCache(context, storage.key)
        val search = LocalSessionSearch(context, storage.searchDatabaseName)
        val serverPrefs = context.getSharedPreferences(PREFS_DASHBOARD_SERVERS, Context.MODE_PRIVATE)
        val introPrefs = context.getSharedPreferences(ProjectIntroduction.PREFS_NAME, Context.MODE_PRIVATE)
        val phonePrefs = context.getSharedPreferences(PREFS_PHONE_ENTRY, Context.MODE_PRIVATE)
        val markerPrefs = context.getSharedPreferences(LOOPBACK_MARKER_PREFS, Context.MODE_PRIVATE)
        val credentialStore = KeystoreNativeCredentialStore(context, origin.toString())
        val serverStore = DashboardServerStore(context)

        val prevServers = serverPrefs.getString(KEY_SERVERS, null)
        val prevActive = serverPrefs.getString(KEY_ACTIVE, null)
        val prevConfirmedHttp = serverPrefs.getString(KEY_CONFIRMED_HTTP, null)
        val hasPrevContinued = introPrefs.contains(ProjectIntroduction.KEY_CONTINUED)
        val prevContinued = introPrefs.getBoolean(ProjectIntroduction.KEY_CONTINUED, false)
        val hasPrevPhoneActive = phonePrefs.contains(KEY_ACTIVE)
        val prevPhoneActive = phonePrefs.getString(KEY_ACTIVE, null)
        val hasPrevSetupLocal = phonePrefs.contains(KEY_SETUP_LOCAL)
        val prevSetupLocal = phonePrefs.getBoolean(KEY_SETUP_LOCAL, false)

        check(
            markerPrefs
                .edit()
                .putBoolean(KEY_MARKER_PRESENT, true)
                .putString(KEY_LOOPBACK_ORIGIN, originString)
                .putBoolean(KEY_HAS_PREV_SERVERS, prevServers != null)
                .apply {
                    if (prevServers != null) putString(KEY_PREV_SERVERS, prevServers) else remove(KEY_PREV_SERVERS)
                }.putBoolean(KEY_HAS_PREV_ACTIVE, prevActive != null)
                .apply {
                    if (prevActive != null) putString(KEY_PREV_ACTIVE, prevActive) else remove(KEY_PREV_ACTIVE)
                }.putBoolean(KEY_HAS_PREV_CONFIRMED_HTTP, prevConfirmedHttp != null)
                .apply {
                    if (prevConfirmedHttp != null) {
                        putString(KEY_PREV_CONFIRMED_HTTP, prevConfirmedHttp)
                    } else {
                        remove(KEY_PREV_CONFIRMED_HTTP)
                    }
                }.putBoolean(KEY_HAS_PREV_CONTINUED, hasPrevContinued)
                .putBoolean(KEY_PREV_CONTINUED, prevContinued)
                .putBoolean(KEY_HAS_PREV_PHONE_ACTIVE, hasPrevPhoneActive && prevPhoneActive != null)
                .apply {
                    if (hasPrevPhoneActive && prevPhoneActive != null) {
                        putString(KEY_PREV_PHONE_ACTIVE, prevPhoneActive)
                    } else {
                        remove(KEY_PREV_PHONE_ACTIVE)
                    }
                }.putBoolean(KEY_HAS_PREV_SETUP_LOCAL, hasPrevSetupLocal)
                .putBoolean(KEY_PREV_SETUP_LOCAL, prevSetupLocal)
                .commit(),
        ) { "Failed to persist loopback cold-start seed marker" }

        try {
            val cacheDir = context.cacheDir ?: error("Missing app cacheDir")
            check(!Files.isSymbolicLink(cacheDir.toPath())) { "App cacheDir must not be a symlink" }
            writeLoopbackCacheFile(cacheDir, LOOPBACK_CERT_FILE, certBytes)
            writeLoopbackCacheFile(cacheDir, LOOPBACK_PORT_FILE, port.toString().toByteArray(Charsets.UTF_8))

            check(
                introPrefs
                    .edit()
                    .putBoolean(ProjectIntroduction.KEY_CONTINUED, true)
                    .commit(),
            ) { "Failed to commit project_introduction prefs" }
            check(
                storage
                    .chatPreferences(context)
                    .edit()
                    .putBoolean(KEY_DEFER_LEGACY_CLAIM, true)
                    .commit(),
            ) { "Failed to commit deferred legacy claim flag" }
            cache.saveDirectory(NativeProfileDirectory(DEFAULT_PROFILE, listOf(DEFAULT_PROFILE)))
            val previewKey = profileSessionKey(DEFAULT_PROFILE, LOOPBACK_SESSION_ID)
            val nowMs = System.currentTimeMillis()
            runBlocking {
                search.recordDirectory(
                    entries =
                        listOf(
                            DirectorySession(
                                sessionId = previewKey,
                                aliases = setOf(previewKey),
                                title = "Synthetic Loopback Cold Start Session",
                                startedAt = nowMs - 60_000L,
                                running = false,
                                lastActiveAt = nowMs,
                                storedSessionId = previewKey,
                                lineageRootId = previewKey,
                                messageCount = 1,
                            ),
                        ),
                    snapshot = true,
                )
                search.checkSeedPreview(previewKey)
                val read = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages = listOf(SessionMessage("assistant", LOOPBACK_CACHED_REPLY, serverId = 1L)),
                    latestPageHasMore = false,
                    read = read,
                )
            }
            credentialStore.write(
                NativeCredentials(
                    accessToken = token,
                    refreshToken = "",
                    expiresAtSeconds = (System.currentTimeMillis() / 1000L) + 86_400L,
                    userId = identity.userId,
                    provider = identity.provider,
                    loginId = LOOPBACK_LOGIN_ID,
                ),
            )
            serverStore.select(server)
            val savedServers = serverPrefs.getString(KEY_SERVERS, null)
            val savedActive = serverPrefs.getString(KEY_ACTIVE, null)
            val savedConfirmedHttp = serverPrefs.getString(KEY_CONFIRMED_HTTP, null)
            check(
                serverPrefs
                    .edit()
                    .apply {
                        if (savedServers != null) putString(KEY_SERVERS, savedServers) else remove(KEY_SERVERS)
                        if (savedActive != null) putString(KEY_ACTIVE, savedActive) else remove(KEY_ACTIVE)
                        if (savedConfirmedHttp != null) {
                            putString(KEY_CONFIRMED_HTTP, savedConfirmedHttp)
                        } else {
                            remove(KEY_CONFIRMED_HTTP)
                        }
                    }.commit(),
            ) { "Failed to commit dashboard_servers prefs" }
            Log.i(
                TAG,
                JSONObject()
                    .put("action", "seed_loopback")
                    .put("origin", originString)
                    .put("port", port)
                    .put("ok", true)
                    .toString(),
            )
        } catch (failure: Throwable) {
            runCatching { clearLoopbackAccount() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    @Test
    fun clearLoopbackAccount() {
        requireExplicitColdStartFixture()
        val serverPrefs = context.getSharedPreferences(PREFS_DASHBOARD_SERVERS, Context.MODE_PRIVATE)
        val introPrefs = context.getSharedPreferences(ProjectIntroduction.PREFS_NAME, Context.MODE_PRIVATE)
        val phonePrefs = context.getSharedPreferences(PREFS_PHONE_ENTRY, Context.MODE_PRIVATE)
        val spacesPrefs = context.getSharedPreferences(PREFS_LOCAL_SPACES, Context.MODE_PRIVATE)
        val markerPrefs = context.getSharedPreferences(LOOPBACK_MARKER_PREFS, Context.MODE_PRIVATE)
        val serverStore = DashboardServerStore(context)

        val hasMarker = markerPrefs.getBoolean(KEY_MARKER_PRESENT, false)
        val markerOrigin = parseValidLoopbackOrigin(markerPrefs.getString(KEY_LOOPBACK_ORIGIN, null))
        val argPortRaw = InstrumentationRegistry.getArguments().getString("loopbackPort").orEmpty()
        val argOrigin =
            argPortRaw
                .toIntOrNull()
                ?.takeIf { argPortRaw == it.toString() && it in MIN_LOOPBACK_PORT..65535 }
                ?.let { parseValidLoopbackOrigin("https://127.0.0.1:$it/") }
        val targetOrigin = markerOrigin ?: argOrigin

        val hasPrevServers = markerPrefs.getBoolean(KEY_HAS_PREV_SERVERS, false)
        val prevServers = if (hasPrevServers) markerPrefs.getString(KEY_PREV_SERVERS, null) else null
        val hasPrevActive = markerPrefs.getBoolean(KEY_HAS_PREV_ACTIVE, false)
        val prevActive = if (hasPrevActive) markerPrefs.getString(KEY_PREV_ACTIVE, null) else null
        val hasPrevConfirmedHttp = markerPrefs.getBoolean(KEY_HAS_PREV_CONFIRMED_HTTP, false)
        val prevConfirmedHttp = if (hasPrevConfirmedHttp) markerPrefs.getString(KEY_PREV_CONFIRMED_HTTP, null) else null
        val hasPrevContinued = markerPrefs.getBoolean(KEY_HAS_PREV_CONTINUED, false)
        val prevContinued = markerPrefs.getBoolean(KEY_PREV_CONTINUED, false)
        val hasPrevPhoneActive = markerPrefs.getBoolean(KEY_HAS_PREV_PHONE_ACTIVE, false)
        val prevPhoneActive = if (hasPrevPhoneActive) markerPrefs.getString(KEY_PREV_PHONE_ACTIVE, null) else null
        val hasPrevSetupLocal = markerPrefs.getBoolean(KEY_HAS_PREV_SETUP_LOCAL, false)
        val prevSetupLocal = markerPrefs.getBoolean(KEY_PREV_SETUP_LOCAL, false)

        val cleanupErrors = mutableListOf<Throwable>()
        runCleanupStep(cleanupErrors, "delete loopback cache cert and port marker") {
            val cacheDir = context.cacheDir ?: return@runCleanupStep
            for (name in listOf(LOOPBACK_CERT_FILE, LOOPBACK_PORT_FILE)) {
                val target = File(cacheDir, name)
                if (target.exists() || Files.isSymbolicLink(target.toPath())) {
                    check(target.delete()) { "Failed to delete loopback cache file: $name" }
                }
            }
        }
        if (targetOrigin != null) {
            val server = DashboardServer(targetOrigin)
            val identity = NativeAccountIdentity(LOOPBACK_USER_ID, PROVIDER)
            val storage = AccountStorageScope.forAccount(targetOrigin, identity)
            val profileAccountUuid = UUID.nameUUIDFromBytes(storage.key.trimEnd('/').toByteArray(Charsets.UTF_8))
            val storageKeyUuid = UUID.nameUUIDFromBytes(storage.key.encodeToByteArray())
            val cache = BotProfileCache(context, storage.key)
            val credentialStore = KeystoreNativeCredentialStore(context, targetOrigin.toString())

            runCleanupStep(cleanupErrors, "clear loopback credentialStore") {
                credentialStore.write(null)
            }
            runCleanupStep(cleanupErrors, "remove loopback server") {
                serverStore.remove(server)
            }
            runCleanupStep(cleanupErrors, "remove loopback mo_dashboard_local_spaces entry") {
                check(
                    spacesPrefs
                        .edit()
                        .remove(storage.identity)
                        .commit(),
                ) { "Failed to remove loopback mo_dashboard_local_spaces entry" }
            }
            runCleanupStep(cleanupErrors, "clear loopback BotProfileCache") {
                cache.forgetDirectory(denied = false)
                cache.clear()
            }
            runCleanupStep(cleanupErrors, "delete loopback SharedPreferences") {
                context.deleteSharedPreferences(storage.chatFile)
                context.deleteSharedPreferences(storage.avatarFile)
                context.deleteSharedPreferences("mo.bot-profiles.$profileAccountUuid")
                for (feature in ACCOUNT_CLEANUP_FEATURES) {
                    context.deleteSharedPreferences(accountPreferenceName(feature, storageKeyUuid))
                }
            }
            runCleanupStep(cleanupErrors, "delete loopback LocalSessionSearch artifacts") {
                clearSeedSearch(storage)
            }
            runCleanupStep(cleanupErrors, "delete loopback filesDir artifacts") {
                File(context.filesDir, "bot-avatars/$profileAccountUuid").deleteRecursively()
                File(context.filesDir, "delivery-evidence/${phoneTextDigest(storage.key)}").deleteRecursively()
            }
        }
        if (hasMarker) {
            runCleanupStep(cleanupErrors, "restore dashboard_servers prefs from loopback marker") {
                check(
                    serverPrefs
                        .edit()
                        .apply {
                            if (prevServers != null) putString(KEY_SERVERS, prevServers) else remove(KEY_SERVERS)
                            if (prevActive != null) putString(KEY_ACTIVE, prevActive) else remove(KEY_ACTIVE)
                            if (prevConfirmedHttp != null) {
                                putString(KEY_CONFIRMED_HTTP, prevConfirmedHttp)
                            } else {
                                remove(KEY_CONFIRMED_HTTP)
                            }
                        }.commit(),
                ) { "Failed to restore dashboard_servers prefs" }
            }
            runCleanupStep(cleanupErrors, "restore project_introduction prefs from loopback marker") {
                check(
                    introPrefs
                        .edit()
                        .apply {
                            if (hasPrevContinued) {
                                putBoolean(ProjectIntroduction.KEY_CONTINUED, prevContinued)
                            } else {
                                remove(ProjectIntroduction.KEY_CONTINUED)
                            }
                        }.commit(),
                ) { "Failed to restore project_introduction prefs" }
            }
            runCleanupStep(cleanupErrors, "restore phone_entry prefs from loopback marker") {
                check(
                    phonePrefs
                        .edit()
                        .apply {
                            if (hasPrevPhoneActive && prevPhoneActive != null) {
                                putString(KEY_ACTIVE, prevPhoneActive)
                            } else {
                                remove(KEY_ACTIVE)
                            }
                            if (hasPrevSetupLocal) {
                                putBoolean(KEY_SETUP_LOCAL, prevSetupLocal)
                            } else {
                                remove(KEY_SETUP_LOCAL)
                            }
                        }.commit(),
                ) { "Failed to restore phone_entry prefs" }
            }
        }
        if (cleanupErrors.isEmpty()) {
            runCleanupStep(cleanupErrors, "delete loopback cold-start seed marker") {
                context.deleteSharedPreferences(LOOPBACK_MARKER_PREFS)
            }
        }
        finalizeCleanup(cleanupErrors)
        Log.i(
            TAG,
            JSONObject()
                .put("action", "clear_loopback")
                .put("ok", true)
                .toString(),
        )
    }

    private fun parseValidLoopbackOrigin(raw: String?): HttpUrl? {
        val parsed = raw?.toHttpUrlOrNull() ?: return null
        return parsed.takeIf {
            it.isHttps &&
                it.host == "127.0.0.1" &&
                it.port >= MIN_LOOPBACK_PORT &&
                it.encodedPath == "/" &&
                it.query == null &&
                it.fragment == null &&
                it.username.isEmpty() &&
                it.password.isEmpty()
        }
    }

    private fun writeLoopbackCacheFile(
        dir: File,
        name: String,
        content: ByteArray,
    ) {
        val target = File(dir, name)
        if (Files.isSymbolicLink(target.toPath())) {
            check(target.delete()) { "Failed to remove symlinked loopback cache file: $name" }
        }
        val temp = File.createTempFile("loopback_", ".tmp", dir)
        try {
            temp.writeBytes(content)
            check(temp.renameTo(target)) { "Failed to move loopback cache file: $name" }
        } catch (failure: Throwable) {
            temp.delete()
            throw failure
        }
    }

    companion object {
        private const val TAG = "ColdStartSeedHelperTest"
        private const val ORIGIN = "https://coldstart-synthetic.example.invalid/"
        private const val USER_ID = "coldstart-synthetic-user"
        private const val PROVIDER = "local"
        private const val DEFAULT_PROFILE = "default"
        private const val SESSION_ID = "sess-coldstart-synthetic"
        private const val LOGIN_ID = "login-coldstart-synthetic"
        private const val CACHED_REPLY = "cached-offline-reply"
        private const val SYNTHETIC_ACCESS_TOKEN = "tok_coldstart_synthetic_access"
        private const val SYNTHETIC_REFRESH_TOKEN = "tok_coldstart_synthetic_refresh"

        private const val PREFS_DASHBOARD_SERVERS = "dashboard_servers"
        private const val PREFS_PHONE_ENTRY = "phone_entry"
        private const val PREFS_LOCAL_SPACES = "mo_dashboard_local_spaces"
        private const val MARKER_PREFS = "cold_start_seed_marker"
        private const val LOOPBACK_MARKER_PREFS = "cold_start_loopback_marker"
        private const val LOOPBACK_USER_ID = "coldstart-loopback-user"
        private const val LOOPBACK_SESSION_ID = "sess-coldstart-loopback"
        private const val LOOPBACK_LOGIN_ID = "login-coldstart-loopback"
        private const val LOOPBACK_CACHED_REPLY = "cached-loopback-reply"
        private const val LOOPBACK_CERT_FILE = "debug_loopback_ca.pem"
        private const val LOOPBACK_PORT_FILE = "debug_loopback_port.txt"
        private const val KEY_LOOPBACK_ORIGIN = "loopback_origin"
        private const val MIN_LOOPBACK_PORT = 1024
        private const val MAX_LOOPBACK_CERT_BYTES = 8192
        private const val MAX_LOOPBACK_CERT_B64_CHARS = 12_000
        private const val MIN_LOOPBACK_TOKEN_LEN = 16
        private const val MAX_LOOPBACK_TOKEN_LEN = 512
        private const val PEM_HEADER = "-----BEGIN CERTIFICATE-----"
        private const val PEM_FOOTER = "-----END CERTIFICATE-----"

        private const val KEY_SERVERS = "servers"
        private const val KEY_ACTIVE = "active"
        private const val KEY_CONFIRMED_HTTP = "confirmed_http"
        private const val KEY_SETUP_LOCAL = "setup_local"
        private const val KEY_DEFER_LEGACY_CLAIM = "dashboard_defer_legacy_claim"

        private const val KEY_MARKER_PRESENT = "marker_present"
        private const val KEY_HAS_PREV_SERVERS = "has_prev_servers"
        private const val KEY_PREV_SERVERS = "prev_servers"
        private const val KEY_HAS_PREV_ACTIVE = "has_prev_active"
        private const val KEY_PREV_ACTIVE = "prev_active"
        private const val KEY_HAS_PREV_CONFIRMED_HTTP = "has_prev_confirmed_http"
        private const val KEY_PREV_CONFIRMED_HTTP = "prev_confirmed_http"
        private const val KEY_HAS_PREV_CONTINUED = "has_prev_continued"
        private const val KEY_PREV_CONTINUED = "prev_continued"
        private const val KEY_HAS_PREV_PHONE_ACTIVE = "has_prev_phone_active"
        private const val KEY_PREV_PHONE_ACTIVE = "prev_phone_active"
        private const val KEY_HAS_PREV_SETUP_LOCAL = "has_prev_setup_local"
        private const val KEY_PREV_SETUP_LOCAL = "prev_setup_local"

        private val ACCOUNT_CLEANUP_FEATURES =
            listOf(
                "groups",
                "groups.index",
                "groups.history",
                "workrooms",
                "results",
                "workspaces",
                "listening",
                "shelves",
                "templates",
                "personalAccess",
                "readingPositions",
                "routineReplyDrafts",
                "subagentScrollAnchors",
                "deniedPhysicalSessions",
                "library_artifacts",
                "sessionDirectoryAccess",
                "sessionChoiceReviews",
                "scheduledDrafts",
                "rewind_recovery",
                "delivery_versions",
                "library_reports",
            )
    }
}
