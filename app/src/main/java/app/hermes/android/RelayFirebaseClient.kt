package app.hermes.android

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

private suspend fun Task<*>.complete() {
    suspendCancellableCoroutine<Unit> { waiting ->
        addOnCompleteListener { done ->
            if (done.isSuccessful) {
                waiting.resumeWith(Result.success(Unit))
            } else {
                waiting.resumeWith(Result.failure(IllegalStateException("FCM registration unavailable")))
            }
        }
    }
}

/** The manifest disables automatic initialization. No operator credential is
 * bundled. Each app instance can opt in to at most one Firebase project. */
internal object RelayFirebaseClient {
    private const val CLEANUP = "firebase-registration-cleanup"
    private val lifecycle = Mutex()

    @Synchronized
    private fun initialize(
        context: Context,
        config: RelayFirebase,
    ): FirebaseApp {
        require(config.packageName == context.packageName)
        val options =
            FirebaseOptions
                .Builder()
                .setApplicationId(config.application)
                .setProjectId(config.project)
                .setApiKey(config.key)
                .setGcmSenderId(config.application.split(':')[1])
                .build()
        val app =
            FirebaseApp.getApps(context).singleOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
                ?: FirebaseApp.initializeApp(context.applicationContext, options)
        check(app.options == options)
        return app
    }

    fun authorized(
        context: Context,
        currentAccount: () -> DashboardAccount? = { DashboardSessions.currentAccount() },
    ): RelayFirebase? {
        if (cleanupPending(context)) return null
        val store = PushRelayStore(context)
        val candidates = store.all().filter { it.firebase != null && it.stage == RelayStage.Active && it.flags.any }
        if (candidates.isEmpty()) return null
        val account = currentAccount() ?: return null
        return candidates
            .filter { store.current(it) && it.belongsTo(account) && account.permitsNotice(context, it.profile) }
            .mapNotNull { it.firebase }
            .distinct()
            .singleOrNull()
    }

    fun restore(context: Context): RelayFirebase? =
        runCatching {
            // Only service creation may reopen the dashboard, and only for an active enrollment.
            val config = authorized(context) { DashboardSessions.get(context).account } ?: return null
            initialize(context, config)
            config
        }.getOrNull()

    suspend fun register(
        context: Context,
        entry: RelayRegistration,
    ) = lifecycle.withLock {
        val config = requireNotNull(entry.firebase)
        check(authorized(context) == config && PushRelayStore(context).current(entry))
        initialize(context, config)
        FirebaseMessaging.getInstance().register().complete()
        val current = FirebaseInstallations.getInstance().id
        current.complete()
        update(context, config, current.result)
    }

    fun update(
        context: Context,
        config: RelayFirebase,
        fid: String,
    ) {
        if (!relayFid.matches(fid) || authorized(context) != config) return
        val store = PushRelayStore(context)
        val account = DashboardSessions.currentAccount() ?: return
        for (entry in store.all()) {
            if (entry.stage == RelayStage.Active &&
                entry.firebase == config &&
                entry.fid != fid &&
                entry.belongsTo(account) &&
                store.current(entry) &&
                account.permitsNotice(context, entry.profile)
            ) {
                runCatching { store.update(entry, fid = fid) }
            }
        }
        RelayJobs.request(context)
    }

    fun cleanupPending(context: Context) = PushRelayStore(context).prefs.contains(CLEANUP)

    fun releaseIfUnused(
        context: Context,
        config: RelayFirebase?,
    ) {
        if (config == null) return
        val store = PushRelayStore(context)
        if (store.all().none { it.firebase != null }) {
            store.prefs.commitRevocation { putString(CLEANUP, config.json().toString()) }
            RelayJobs.request(context)
        }
    }

    suspend fun cleanup(context: Context) =
        lifecycle.withLock {
            val store = PushRelayStore(context)
            val raw = store.prefs.getString(CLEANUP, null) ?: return@withLock
            if (store.all().any { it.firebase != null }) return@withLock
            val config = RelayFirebase.read(StrictJsonReader(raw).read() as JSONObject)
            val app = initialize(context, config)
            FirebaseMessaging.getInstance().unregister().complete()
            FirebaseInstallations.getInstance().delete().complete()
            app.delete()
            store.prefs.commitRevocation { remove(CLEANUP) }
            RelayJobs.arm(context)
        }
}

/** FCM supplies a wake signal only. It never selects a conversation, sets a
 * badge, submits an approval or carries the Dashboard session. */
class RelayMessagingService : FirebaseMessagingService() {
    @Volatile private var project: RelayFirebase? = null

    override fun onCreate() {
        super.onCreate()
        project = RelayFirebaseClient.restore(applicationContext)
    }

    override fun onRegistered(installationId: String) {
        val config = project ?: return
        if (RelayFirebaseClient.authorized(this) != config) return
        val app = applicationContext
        FirebaseInstallations.getInstance().id.addOnSuccessListener { current ->
            if (current == installationId) RelayFirebaseClient.update(app, config, current)
        }
    }

    override fun onUnregistered(installationId: String) {
        val config = project ?: return
        val app = applicationContext
        if (RelayFirebaseClient.authorized(app) != config) return
        val account = DashboardSessions.currentAccount() ?: return
        val store = PushRelayStore(app)
        for (entry in store.all()) {
            if (entry.stage == RelayStage.Active &&
                entry.firebase == config &&
                entry.fid == installationId &&
                entry.belongsTo(account) &&
                store.current(entry) &&
                account.permitsNotice(app, entry.profile)
            ) {
                runCatching { store.update(entry, fid = null) }
            }
        }
        RelayJobs.request(app)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val config = project ?: return
        if (message.notification == null &&
            message.from == config.application.split(':')[1] &&
            message.data == mapOf("hermes_sync" to "1") &&
            RelayFirebaseClient.authorized(this) == config
        ) {
            RelayJobs.request(applicationContext, urgent = true)
        }
    }

    override fun onDeletedMessages() {
        if (project != null && RelayFirebaseClient.authorized(this) == project) RelayJobs.request(applicationContext)
    }
}
