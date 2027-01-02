package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class MainThreadOffloadTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class RecordingDevice(
        private val files: File,
        private val cache: File,
        private val onPrefsLookup: (String) -> Unit = {},
        private val wrapPrefs: (String, SharedPreferences) -> SharedPreferences = { _, prefs -> prefs },
    ) : ContextWrapper(null) {
        private val backing = DeliveryPersistenceTest.Device(files)

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = files

        override fun getCacheDir(): File = cache

        override fun getNoBackupFilesDir(): File = files

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            onPrefsLookup(name)
            return wrapPrefs(name, backing.getSharedPreferences(name, mode))
        }

        override fun getSystemService(name: String): Any? = null

        override fun getSystemServiceName(serviceClass: Class<*>): String? = null
    }

    private class ThreadRecordingPrefs(
        private val delegate: SharedPreferences,
        private val onGetString: (String?) -> Unit,
    ) : SharedPreferences by delegate {
        override fun getString(
            key: String?,
            defValue: String?,
        ): String? {
            onGetString(key)
            return delegate.getString(key, defValue)
        }
    }

    private fun fakeApi(
        origin: String,
        userId: String? = null,
        provider: String = "nous",
        accountMeUserId: String? = null,
    ): Api {
        val url = origin.toHttpUrl()
        val client =
            if (accountMeUserId == null) {
                OkHttpClient()
            } else {
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val body =
                            JSONObject()
                                .put("authenticated", true)
                                .put("provider", provider)
                                .put("user_id", accountMeUserId)
                                .toString()
                                .toResponseBody("application/json".toMediaType())
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body)
                            .build()
                    }.build()
            }
        var current =
            userId?.let {
                NativeCredentials(
                    accessToken = "access-token",
                    refreshToken = "refresh-token",
                    expiresAtSeconds = System.currentTimeMillis() / 1_000L + 3_600L,
                    userId = it,
                    provider = provider,
                )
            }
        val creds =
            object : NativeCredentialStore {
                override fun read(): NativeCredentials? = current

                override fun write(credentials: NativeCredentials?) {
                    current = credentials
                }
            }
        return Api(url, client, HermesNativeAuth(url, client, creds))
    }

    private fun setDashboardField(
        dashboard: DashboardSessions,
        name: String,
        value: Any?,
    ) {
        val field = DashboardSessions::class.java.getDeclaredField(name).apply { isAccessible = true }
        field.set(dashboard, value)
    }

    private fun setDashboardState(
        dashboard: DashboardSessions,
        name: String,
        value: Any?,
    ) {
        val delegate =
            DashboardSessions::class.java
                .getDeclaredField("$name\$delegate")
                .apply { isAccessible = true }
                .get(dashboard)
        @Suppress("UNCHECKED_CAST")
        (delegate as MutableState<Any?>).value = value
    }

    @Suppress("UNCHECKED_CAST")
    private fun secondaryMap(dashboard: DashboardSessions): Map<DashboardServer, Api> =
        DashboardSessions::class.java
            .getDeclaredField("secondary")
            .apply { isAccessible = true }
            .get(dashboard) as Map<DashboardServer, Api>

    private fun newDevice(
        onPrefsLookup: (String) -> Unit = {},
        wrapPrefs: (String, SharedPreferences) -> SharedPreferences = { _, prefs -> prefs },
    ): RecordingDevice =
        RecordingDevice(
            files = temporary.newFolder(),
            cache = temporary.newFolder(),
            onPrefsLookup = onPrefsLookup,
            wrapPrefs = wrapPrefs,
        )

    private fun namedExecutor(threadName: String) = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, threadName) }

    @Test
    fun taskBoardReadsSavedPeerCredentialOnIoDispatcherAndCancelsCleanly() =
        runBlocking {
            val lookupThreads = Collections.synchronizedList(mutableListOf<String>())
            val publishThreads = Collections.synchronizedList(mutableListOf<String>())
            val enteredLookup = CountDownLatch(1)
            val releaseLookup = CountDownLatch(1)
            val gateLookup = AtomicBoolean(false)
            val device =
                newDevice(
                    onPrefsLookup = { name ->
                        if (name == "hermes_native_login") {
                            lookupThreads += Thread.currentThread().name.substringBefore(" @")
                            if (gateLookup.get()) {
                                enteredLookup.countDown()
                                releaseLookup.await(5, TimeUnit.SECONDS)
                            }
                        }
                    },
                )
            val primary = fakeApi("https://alpha.example", userId = "user-1")
            val primaryServer = DashboardServer(primary.origin)
            val peerServer = DashboardServer("https://beta.example".toHttpUrl())
            val dashboard = DashboardSessions(device, createApi = { _, url -> fakeApi(url.toString()) })
            dashboard.addServer(primaryServer)
            dashboard.addServer(peerServer)
            val storage = AccountStorageScope.forAccount(primary.origin, NativeAccountIdentity(userId = "user-1", provider = "nous"))
            val account = DashboardAccount(primary, storage, "user-1")
            setDashboardState(dashboard, "selected", primaryServer)
            setDashboardField(dashboard, "api", primary)
            setDashboardState(dashboard, "account", account)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val ioExecutor = namedExecutor("taskboard-io-test")
            val ioDispatcher = ioExecutor.asCoroutineDispatcher()
            try {
                val prefs = device.getSharedPreferences("taskboard-test", Context.MODE_PRIVATE)
                val state =
                    ChatState(ComposerDraftStore(prefs)).apply {
                        logged = true
                        authGeneration = 1
                    }
                val profiles =
                    BotProfileStore(
                        client = BotProfileClient(primary.nativeGateway),
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                val sprint = SprintWorkspaceController(device, primary, storage.key, scope, { 1 }, { true })
                val access = TaskAccess(primary, state, profiles, sprint)
                val board = TaskBoard(primary, dashboard, access, sprint, uiAuth = 1, ioDispatcher = ioDispatcher)
                val localSlice = CommandCenterServerSlice(primaryServer.originKey, "Alpha", emptySet())
                val callerThread = Thread.currentThread().name.substringBefore(" @")

                board.refresh(localSlice, emptyMap()) {
                    publishThreads += Thread.currentThread().name.substringBefore(" @")
                }
                assertEquals(listOf("taskboard-io-test"), lookupThreads)
                assertTrue(publishThreads.isNotEmpty())
                assertTrue(publishThreads.all { it == callerThread })
                assertFalse(publishThreads.contains("taskboard-io-test"))

                // Cancelling while savedServerCredentialUserId is blocked must fail closed without publishing peer slices.
                lookupThreads.clear()
                publishThreads.clear()
                gateLookup.set(true)
                val job =
                    async(Dispatchers.Default) {
                        board.refresh(localSlice, emptyMap()) {
                            publishThreads += Thread.currentThread().name.substringBefore(" @")
                        }
                    }
                assertTrue(enteredLookup.await(5, TimeUnit.SECONDS))
                val countBeforeCancel = publishThreads.size
                job.cancel()
                releaseLookup.countDown()
                job.join()
                assertTrue(job.isCancelled)
                assertEquals(countBeforeCancel, publishThreads.size)
            } finally {
                releaseLookup.countDown()
                scope.cancel()
                ioExecutor.shutdown()
                ioExecutor.awaitTermination(5, TimeUnit.SECONDS)
            }
        }

    @Test
    fun dashboardSessionsOffloadsCreateApiAndDeactivatesOnCancelOrStaleSwitch() =
        runBlocking {
            val createThreads = Collections.synchronizedList(mutableListOf<String>())
            val enteredCreate = CountDownLatch(1)
            val releaseCreate = CountDownLatch(1)
            val gateCreate = AtomicBoolean(false)
            val device = newDevice()
            val primary = fakeApi("https://alpha.example", userId = "user-1")
            val primaryServer = DashboardServer(primary.origin)
            val peerServer = DashboardServer("https://beta.example".toHttpUrl())
            val ioExecutor = namedExecutor("dashboard-io-test")
            val ioDispatcher = ioExecutor.asCoroutineDispatcher()
            try {
                val dashboard =
                    DashboardSessions(
                        context = device,
                        createApi = { _, url ->
                            createThreads += Thread.currentThread().name.substringBefore(" @")
                            if (gateCreate.get()) {
                                enteredCreate.countDown()
                                releaseCreate.await(5, TimeUnit.SECONDS)
                            }
                            fakeApi(url.toString(), userId = "user-2")
                        },
                        ioDispatcher = ioDispatcher,
                    )
                dashboard.addServer(primaryServer)
                dashboard.addServer(peerServer)
                val storage = AccountStorageScope.forAccount(primary.origin, NativeAccountIdentity(userId = "user-1", provider = "nous"))
                val account = DashboardAccount(primary, storage, "user-1")
                setDashboardState(dashboard, "selected", primaryServer)
                setDashboardField(dashboard, "api", primary)
                setDashboardState(dashboard, "account", account)

                val callerThread = Thread.currentThread().name.substringBefore(" @")
                var blockThread: String? = null
                val result =
                    dashboard.withSavedPeerApi(peerServer.originKey) { peerApi ->
                        blockThread = Thread.currentThread().name.substringBefore(" @")
                        peerApi.userId
                    }
                assertEquals("user-2", result)
                assertEquals(listOf("dashboard-io-test"), createThreads)
                assertEquals(callerThread, blockThread)
                assertTrue(secondaryMap(dashboard).isEmpty())

                // Cancel mid-createApi: must propagate cancellation and keep secondary empty.
                gateCreate.set(true)
                val cancelledJob =
                    async(Dispatchers.Default) {
                        dashboard.withSavedPeerApi(peerServer.originKey) { it.userId }
                    }
                assertTrue(enteredCreate.await(5, TimeUnit.SECONDS))
                cancelledJob.cancel()
                releaseCreate.countDown()
                cancelledJob.join()
                assertTrue(cancelledJob.isCancelled)
                assertTrue(secondaryMap(dashboard).isEmpty())

                // Stale switch token mid-createApi: must return SWITCH_CANCELLED without touching selected/account.
                val enteredSwitch = CountDownLatch(1)
                val releaseSwitch = CountDownLatch(1)
                val staleDashboard =
                    DashboardSessions(
                        context = device,
                        createApi = { _, url ->
                            enteredSwitch.countDown()
                            releaseSwitch.await(5, TimeUnit.SECONDS)
                            fakeApi(url.toString(), userId = "user-2", accountMeUserId = "user-2")
                        },
                        ioDispatcher = ioDispatcher,
                    )
                staleDashboard.addServer(primaryServer)
                staleDashboard.addServer(peerServer)
                setDashboardState(staleDashboard, "selected", primaryServer)
                setDashboardField(staleDashboard, "api", primary)
                setDashboardState(staleDashboard, "account", account)

                val switchJob = async(Dispatchers.Default) { staleDashboard.switchTo(peerServer) }
                try {
                    assertTrue(enteredSwitch.await(5, TimeUnit.SECONDS))
                    staleDashboard.beginSwitch()
                    releaseSwitch.countDown()
                    assertEquals(DashboardSessions.SWITCH_CANCELLED, switchJob.await())
                    assertEquals(primaryServer, staleDashboard.selected)
                    assertEquals(account, staleDashboard.account)
                    assertTrue(secondaryMap(staleDashboard).isEmpty())
                } finally {
                    releaseSwitch.countDown()
                }
            } finally {
                releaseCreate.countDown()
                ioExecutor.shutdown()
                ioExecutor.awaitTermination(5, TimeUnit.SECONDS)
            }
        }

    @Test
    fun dashboardSessionsBorrowClosesUndeliveredApiExactlyOnceWhenCancelledBeforeHandoff() =
        runTest {
            val device = newDevice()
            val primary = fakeApi("https://alpha.example", userId = "user-1")
            val primaryServer = DashboardServer(primary.origin)
            val peerServer = DashboardServer("https://beta.example".toHttpUrl())
            val callerDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
            val ioDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
            val callerScope = CoroutineScope(SupervisorJob() + callerDispatcher)
            val createCalls = AtomicInteger(0)
            val deactivateCalls = AtomicInteger(0)
            val createdApis = mutableListOf<Api>()
            val blockEntered = AtomicBoolean(false)
            val caughtCancellation = AtomicBoolean(false)
            try {
                val dashboard =
                    DashboardSessions(
                        context = device,
                        createApi = { _, url ->
                            createCalls.incrementAndGet()
                            fakeApi(url.toString(), userId = "user-2").also { createdApis += it }
                        },
                        ioDispatcher = ioDispatcher,
                        deactivateApi = { api ->
                            deactivateCalls.incrementAndGet()
                            api.deactivate()
                        },
                    )
                dashboard.addServer(primaryServer)
                dashboard.addServer(peerServer)
                val storage = AccountStorageScope.forAccount(primary.origin, NativeAccountIdentity(userId = "user-1", provider = "nous"))
                setDashboardState(dashboard, "selected", primaryServer)
                setDashboardField(dashboard, "api", primary)
                setDashboardState(dashboard, "account", DashboardAccount(primary, storage, "user-1"))

                val job =
                    callerScope.async {
                        try {
                            dashboard.withSavedPeerApi(peerServer.originKey) {
                                blockEntered.set(true)
                                it.userId
                            }
                        } catch (cancelled: CancellationException) {
                            caughtCancellation.set(true)
                            throw cancelled
                        }
                    }

                // Step 1: caller enters borrow() and dispatches createApi() onto ioDispatcher.
                callerDispatcher.scheduler.runCurrent()
                assertEquals(0, createCalls.get())
                assertEquals(0, deactivateCalls.get())

                // Step 2: createApi() completes inside withContext(ioDispatcher), but caller has not resumed yet.
                ioDispatcher.scheduler.runCurrent()
                assertEquals(1, createCalls.get())
                assertEquals(0, deactivateCalls.get())
                assertFalse(blockEntered.get())
                assertTrue(secondaryMap(dashboard).isEmpty())
                val undelivered = createdApis.single()
                assertTrue(undelivered.hasSession())

                // Step 3: cancel before withContext returns/assigns the created Api handle to the caller.
                job.cancel()
                drainSchedulers(callerDispatcher, ioDispatcher) { job.isCompleted }

                assertTrue(job.isCancelled)
                assertTrue(caughtCancellation.get())
                assertFalse(blockEntered.get())
                assertTrue(secondaryMap(dashboard).isEmpty())
                assertEquals(1, deactivateCalls.get())
                assertFalse(undelivered.hasSession())

                // Step 4: normal path returns without early close and deactivates once in caller finally.
                val deactivateAtBlock = AtomicInteger(-1)
                val successJob =
                    callerScope.async {
                        dashboard.withSavedPeerApi(peerServer.originKey) { peerApi ->
                            deactivateAtBlock.set(deactivateCalls.get())
                            peerApi.userId
                        }
                    }
                drainSchedulers(callerDispatcher, ioDispatcher) { successJob.isCompleted }
                assertEquals("user-2", successJob.await())
                assertEquals(1, deactivateAtBlock.get())
                assertEquals(2, deactivateCalls.get())
                assertTrue(secondaryMap(dashboard).isEmpty())

                // Step 5: non-cancellation failure after createApi (stale stillCurrent) closes undelivered Api once.
                val switchDashboard =
                    DashboardSessions(
                        context = device,
                        createApi = { _, url ->
                            fakeApi(url.toString(), userId = "user-2", accountMeUserId = "user-2").also { createdApis += it }
                        },
                        ioDispatcher = ioDispatcher,
                        deactivateApi = { api ->
                            deactivateCalls.incrementAndGet()
                            api.deactivate()
                        },
                    )
                switchDashboard.addServer(primaryServer)
                switchDashboard.addServer(peerServer)
                setDashboardState(switchDashboard, "selected", primaryServer)
                setDashboardField(switchDashboard, "api", primary)
                setDashboardState(switchDashboard, "account", DashboardAccount(primary, storage, "user-1"))
                val switchJob = callerScope.async { switchDashboard.switchTo(peerServer) }
                callerDispatcher.scheduler.runCurrent()
                ioDispatcher.scheduler.runCurrent()
                // Invalidate before caller resumes borrow() from withContext(ioDispatcher).
                switchDashboard.beginSwitch()
                drainSchedulers(callerDispatcher, ioDispatcher) { switchJob.isCompleted }
                assertEquals(DashboardSessions.SWITCH_CANCELLED, switchJob.await())
                assertEquals(3, deactivateCalls.get())
                assertFalse(createdApis.last().hasSession())
                assertTrue(secondaryMap(switchDashboard).isEmpty())
            } finally {
                callerScope.cancel()
            }
        }

    @Test
    fun dashboardSessionsConcurrentBorrowKeepsSingleSecondaryAndDeactivatesLoserOnce() =
        runTest {
            val device = newDevice()
            val primary = fakeApi("https://alpha.example", userId = "user-1")
            val primaryServer = DashboardServer(primary.origin)
            val peerServer = DashboardServer("https://beta.example".toHttpUrl())
            val callerDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
            val ioDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
            val callerScope = CoroutineScope(SupervisorJob() + callerDispatcher)
            val createCalls = AtomicInteger(0)
            val deactivateCalls = AtomicInteger(0)
            val createdApis = mutableListOf<Api>()
            val holdWinner = CompletableDeferred<Unit>()
            try {
                val dashboard =
                    DashboardSessions(
                        context = device,
                        createApi = { _, url ->
                            createCalls.incrementAndGet()
                            fakeApi(url.toString(), userId = "user-2").also { createdApis += it }
                        },
                        ioDispatcher = ioDispatcher,
                        deactivateApi = { api ->
                            deactivateCalls.incrementAndGet()
                            api.deactivate()
                        },
                    )
                dashboard.addServer(primaryServer)
                dashboard.addServer(peerServer)
                val storage = AccountStorageScope.forAccount(primary.origin, NativeAccountIdentity(userId = "user-1", provider = "nous"))
                setDashboardState(dashboard, "selected", primaryServer)
                setDashboardField(dashboard, "api", primary)
                setDashboardState(dashboard, "account", DashboardAccount(primary, storage, "user-1"))

                val first =
                    callerScope.async {
                        dashboard.withSavedPeerApi(peerServer.originKey) { peerApi ->
                            holdWinner.await()
                            peerApi.userId
                        }
                    }
                val second =
                    callerScope.async {
                        runCatching {
                            dashboard.withSavedPeerApi(peerServer.originKey) { it.userId }
                        }
                    }

                // Both pass the initial secondary check before either createApi() returns.
                callerDispatcher.scheduler.runCurrent()
                assertEquals(0, createCalls.get())

                ioDispatcher.scheduler.runCurrent()
                assertEquals(2, createCalls.get())
                assertEquals(0, deactivateCalls.get())
                assertTrue(secondaryMap(dashboard).isEmpty())

                drainSchedulers(callerDispatcher, ioDispatcher) { second.isCompleted }
                assertTrue(second.await().isFailure)
                assertEquals(1, deactivateCalls.get())
                val survivor = secondaryMap(dashboard)[peerServer]
                val winner = createdApis[0]
                val loser = createdApis[1]
                assertTrue(survivor === winner)
                assertTrue(winner.hasSession())
                assertFalse(loser.hasSession())

                holdWinner.complete(Unit)
                drainSchedulers(callerDispatcher, ioDispatcher) { first.isCompleted }
                assertEquals("user-2", first.await())
                assertEquals(2, deactivateCalls.get())
                assertTrue(secondaryMap(dashboard).isEmpty())
            } finally {
                holdWinner.complete(Unit)
                callerScope.cancel()
            }
        }

    @Test
    fun dashboardSessionsBorrowCleanupFailureDoesNotMaskCancellationException() =
        runTest {
            val device = newDevice()
            val primary = fakeApi("https://alpha.example", userId = "user-1")
            val primaryServer = DashboardServer(primary.origin)
            val peerServer = DashboardServer("https://beta.example".toHttpUrl())
            val callerDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
            val ioDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
            val callerScope = CoroutineScope(SupervisorJob() + callerDispatcher)
            val deactivateCalls = AtomicInteger(0)
            var caught: Throwable? = null
            try {
                val dashboard =
                    DashboardSessions(
                        context = device,
                        createApi = { _, url -> fakeApi(url.toString(), userId = "user-2") },
                        ioDispatcher = ioDispatcher,
                        deactivateApi = { api ->
                            deactivateCalls.incrementAndGet()
                            api.deactivate()
                            throw IllegalStateException("cleanup boom")
                        },
                    )
                dashboard.addServer(primaryServer)
                dashboard.addServer(peerServer)
                val storage = AccountStorageScope.forAccount(primary.origin, NativeAccountIdentity(userId = "user-1", provider = "nous"))
                setDashboardState(dashboard, "selected", primaryServer)
                setDashboardField(dashboard, "api", primary)
                setDashboardState(dashboard, "account", DashboardAccount(primary, storage, "user-1"))

                val job =
                    callerScope.async {
                        try {
                            dashboard.withSavedPeerApi(peerServer.originKey) { it.userId }
                        } catch (error: Throwable) {
                            caught = error
                            throw error
                        }
                    }
                callerDispatcher.scheduler.runCurrent()
                ioDispatcher.scheduler.runCurrent()
                job.cancel()
                drainSchedulers(callerDispatcher, ioDispatcher) { job.isCompleted }

                assertTrue(job.isCancelled)
                assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
                assertEquals(listOf("cleanup boom"), caught?.suppressed?.map { it.message })
                assertEquals(1, deactivateCalls.get())
                assertTrue(secondaryMap(dashboard).isEmpty())
            } finally {
                callerScope.cancel()
            }
        }

    private fun drainSchedulers(
        first: TestDispatcher,
        second: TestDispatcher,
        done: () -> Boolean = { false },
    ) {
        repeat(64) {
            first.scheduler.runCurrent()
            second.scheduler.runCurrent()
            if (done()) return
        }
    }

    @Test
    fun dashboardSessionsSwitchToRunsMigrationOpenAndShouldOfferOnIoDispatcher() =
        runBlocking {
            val migrationReadThreads = Collections.synchronizedMap(mutableMapOf<String, MutableList<String>>())
            val createThreads = Collections.synchronizedList(mutableListOf<String>())
            val device =
                newDevice(
                    wrapPrefs = { name, prefs ->
                        if (name == "mo_dashboard_local_spaces") {
                            ThreadRecordingPrefs(prefs) { key ->
                                if (key != null) {
                                    synchronized(migrationReadThreads) {
                                        val threadName = Thread.currentThread().name.substringBefore(" @")
                                        migrationReadThreads.getOrPut(key) { mutableListOf() }.add(threadName)
                                    }
                                }
                            }
                        } else {
                            prefs
                        }
                    },
                )
            val primary = fakeApi("https://alpha.example", userId = "user-1")
            val primaryServer = DashboardServer(primary.origin)
            val peerServer = DashboardServer("https://beta.example".toHttpUrl())
            val peerStorage = AccountStorageScope.forAccount(peerServer.origin, NativeAccountIdentity(userId = "user-2", provider = "nous"))
            val ioExecutor = namedExecutor("switch-io-test")
            val ioDispatcher = ioExecutor.asCoroutineDispatcher()
            try {
                val dashboard =
                    DashboardSessions(
                        context = device,
                        createApi = { _, url ->
                            createThreads += Thread.currentThread().name.substringBefore(" @")
                            fakeApi(url.toString(), userId = "user-2", accountMeUserId = "user-2")
                        },
                        ioDispatcher = ioDispatcher,
                    )
                dashboard.addServer(primaryServer)
                dashboard.addServer(peerServer)
                val primaryStorage =
                    AccountStorageScope.forAccount(
                        primary.origin,
                        NativeAccountIdentity(userId = "user-1", provider = "nous"),
                    )
                setDashboardState(dashboard, "selected", primaryServer)
                setDashboardField(dashboard, "api", primary)
                setDashboardState(dashboard, "account", DashboardAccount(primary, primaryStorage, "user-1"))
                synchronized(migrationReadThreads) { migrationReadThreads.clear() }

                val outcome = dashboard.switchTo(peerServer)
                assertEquals(null, outcome)
                assertEquals(peerServer, dashboard.selected)
                assertEquals(peerStorage.identity, dashboard.account?.storage?.identity)
                assertEquals(
                    ResultReminderOwner(peerStorage.key, peerServer.origin.toString(), "user-2"),
                    dashboard.account?.reminderOwner,
                )
                assertEquals(listOf("switch-io-test"), createThreads)
                val peerIndexReads = migrationReadThreads[peerStorage.identity].orEmpty()
                assertTrue(
                    "Expected migration.open + shouldOffer reads on IO thread, got $peerIndexReads",
                    peerIndexReads.size >= 2,
                )
                assertTrue(peerIndexReads.all { it == "switch-io-test" })
                assertTrue(secondaryMap(dashboard).isEmpty())
            } finally {
                ioExecutor.shutdown()
                ioExecutor.awaitTermination(5, TimeUnit.SECONDS)
            }
        }

    @Test
    fun pushRelayBindAttachesObserversImmediatelyAndRunsWorkOnIoDispatcher() =
        runBlocking {
            val device = newDevice()
            val api = fakeApi("https://alpha.example", userId = "user-1")
            val storage = AccountStorageScope.forAccount(api.origin, NativeAccountIdentity(userId = "user-1", provider = "nous"))
            val account = DashboardAccount(api, storage, "user-1")
            val install = "a".repeat(64)
            val target = RelayTarget(install, "https://relay.invalid/app".toHttpUrl())
            val memory = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val store = PushRelayStore(memory, cancel = {})
            val reg = RelayRegistration(relayNonce(), "rose", relayScope(storage.identity, "rose", install), target, RelayFlags(true, true))
            assertTrue(store.reserve(reg))
            val active = store.activate(reg)
            val nowSec = System.currentTimeMillis() / 1_000L
            val ev = RelayEvent(phoneTextDigest("ev-1"), "session", "reply", 1L, nowSec - 10, nowSec + 600)
            val ready = store.merge(active, RelayPage(nowSec, 0, mapOf(ev to RelayDisposition.Ready)), nowSec).single()
            val bound = requireNotNull(store.bind(active, ready, phoneTextDigest("stamp-1"), nowSec))
            val claimed = requireNotNull(store.beginClaim(active, bound))
            val posted = requireNotNull(store.publish(active, claimed) { true })
            val expectedToken = requireNotNull(posted.token)

            val storeThreads = Collections.synchronizedList(mutableListOf<String>())
            val retainCalls = Collections.synchronizedList(mutableListOf<Pair<String, Set<String>>>())
            val armThreads = Collections.synchronizedList(mutableListOf<String>())
            val requestCalls = AtomicInteger(0)
            val finished = CountDownLatch(1)
            val ioExecutor = namedExecutor("relay-io-test")
            val ioDispatcher = ioExecutor.asCoroutineDispatcher()
            try {
                PushRelayCoordinator.bind(
                    context = device,
                    account = account,
                    ioDispatcher = ioDispatcher,
                    storeProvider = {
                        storeThreads += Thread.currentThread().name.substringBefore(" @")
                        store
                    },
                    retainNotifications = { _, tokens ->
                        retainCalls += Thread.currentThread().name.substringBefore(" @") to tokens
                    },
                    armJobs = {
                        armThreads += Thread.currentThread().name.substringBefore(" @")
                        finished.countDown()
                        true
                    },
                    requestJobs = { requestCalls.incrementAndGet() },
                    isAccountActive = { true },
                )
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                assertEquals(listOf("relay-io-test"), storeThreads)
                assertEquals(listOf("relay-io-test" to setOf(expectedToken)), retainCalls)
                assertEquals(listOf("relay-io-test"), armThreads)
                assertEquals(0, requestCalls.get())
            } finally {
                ioExecutor.shutdown()
                ioExecutor.awaitTermination(5, TimeUnit.SECONDS)
            }
        }

    @Test
    fun pushRelayBindSkipsDelayedIoWorkWhenLockedOrInactive() =
        runTest {
            val device = newDevice()
            val api = fakeApi("https://alpha.example", userId = "user-1")
            val storage = AccountStorageScope.forAccount(api.origin, NativeAccountIdentity(userId = "user-1", provider = "nous"))
            val account = DashboardAccount(api, storage, "user-1")
            val install = "b".repeat(64)
            val target = RelayTarget(install, "https://relay.invalid/app".toHttpUrl())
            val memory = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val store = PushRelayStore(memory, cancel = {})
            val reg = RelayRegistration(relayNonce(), "rose", relayScope(storage.identity, "rose", install), target, RelayFlags(true, true))
            assertTrue(store.reserve(reg))
            store.activate(reg)

            val ioDispatcher = StandardTestDispatcher()
            val storeCalls = AtomicInteger(0)
            val retainCalls = mutableListOf<Set<String>>()
            val armCalls = AtomicInteger(0)
            val requestCalls = AtomicInteger(0)
            PushRelayCoordinator.bind(
                context = device,
                account = account,
                ioDispatcher = ioDispatcher,
                storeProvider = {
                    storeCalls.incrementAndGet()
                    store
                },
                retainNotifications = { _, tokens -> retainCalls += tokens },
                armJobs = {
                    armCalls.incrementAndGet()
                    true
                },
                requestJobs = { requestCalls.incrementAndGet() },
                isAccountActive = { true },
            )
            // Observers are attached synchronously; IO work has not executed yet.
            assertEquals(0, storeCalls.get())
            assertTrue(retainCalls.isEmpty())
            assertEquals(0, armCalls.get())

            account.lockViews()
            // Detach must not perform store or notification I/O synchronously on the caller thread.
            assertEquals(0, storeCalls.get())
            assertTrue(retainCalls.isEmpty())

            ioDispatcher.scheduler.advanceUntilIdle()
            assertEquals(listOf(emptySet<String>()), retainCalls)
            assertEquals(0, armCalls.get())
            assertEquals(0, requestCalls.get())

            // Account deactivated mid-IO before retain/arm: must fail closed without notifying or arming.
            retainCalls.clear()
            val activeMidIo = AtomicBoolean(true)
            val secondAccount = DashboardAccount(api, storage, "user-1")
            PushRelayCoordinator.bind(
                context = device,
                account = secondAccount,
                ioDispatcher = ioDispatcher,
                storeProvider = {
                    activeMidIo.set(false)
                    store
                },
                retainNotifications = { _, tokens -> retainCalls += tokens },
                armJobs = {
                    armCalls.incrementAndGet()
                    true
                },
                requestJobs = { requestCalls.incrementAndGet() },
                isAccountActive = { activeMidIo.get() },
            )
            ioDispatcher.scheduler.advanceUntilIdle()
            assertTrue(retainCalls.isEmpty())
            assertEquals(0, armCalls.get())
            assertEquals(0, requestCalls.get())
        }

    @Test
    fun pushRelayBindFailsClosedWhenCurrentAccountIsNullAndSerializesDetachAgainstIo() =
        runBlocking {
            val device = newDevice()
            val api = fakeApi("https://alpha.example", userId = "user-1")
            val storage = AccountStorageScope.forAccount(api.origin, NativeAccountIdentity(userId = "user-1", provider = "nous"))
            val account = DashboardAccount(api, storage, "user-1")
            val install = "c".repeat(64)
            val target = RelayTarget(install, "https://relay.invalid/app".toHttpUrl())
            val memory = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val store = PushRelayStore(memory, cancel = {})
            val reg = RelayRegistration(relayNonce(), "rose", relayScope(storage.identity, "rose", install), target, RelayFlags(true, true))
            assertTrue(store.reserve(reg))
            val active = store.activate(reg)
            val nowSec = System.currentTimeMillis() / 1_000L
            val ev = RelayEvent(phoneTextDigest("ev-2"), "session", "reply", 1L, nowSec - 10, nowSec + 600)
            val ready = store.merge(active, RelayPage(nowSec, 0, mapOf(ev to RelayDisposition.Ready)), nowSec).single()
            val bound = requireNotNull(store.bind(active, ready, phoneTextDigest("stamp-2"), nowSec))
            val claimed = requireNotNull(store.beginClaim(active, bound))
            val posted = requireNotNull(store.publish(active, claimed) { true })
            val expectedToken = requireNotNull(posted.token)

            val instanceField = DashboardSessions::class.java.getDeclaredField("instance").apply { isAccessible = true }
            val previousInstance = instanceField.get(null)
            instanceField.set(null, null)
            val pool = Executors.newFixedThreadPool(2) { runnable -> Thread(runnable, "relay-lock-test") }
            val ioDispatcher = pool.asCoroutineDispatcher()
            val releaseStartupRetain = CountDownLatch(1)
            try {
                assertNull(DashboardSessions.currentAccount())
                assertTrue(account.signedInForReminders())

                // Default isAccountActive must fail closed when DashboardSessions.currentAccount() is null.
                val nullDispatcher = StandardTestDispatcher()
                val nullStoreCalls = AtomicInteger(0)
                val nullRetainCalls = AtomicInteger(0)
                val nullArmCalls = AtomicInteger(0)
                val nullRequestCalls = AtomicInteger(0)
                PushRelayCoordinator.bind(
                    context = device,
                    account = account,
                    ioDispatcher = nullDispatcher,
                    storeProvider = {
                        nullStoreCalls.incrementAndGet()
                        store
                    },
                    retainNotifications = { _, _ -> nullRetainCalls.incrementAndGet() },
                    armJobs = {
                        nullArmCalls.incrementAndGet()
                        true
                    },
                    requestJobs = { nullRequestCalls.incrementAndGet() },
                )
                nullDispatcher.scheduler.advanceUntilIdle()
                assertEquals(0, nullStoreCalls.get())
                assertEquals(0, nullRetainCalls.get())
                assertEquals(0, nullArmCalls.get())
                assertEquals(0, nullRequestCalls.get())

                // Detach during startup retainNotifications must never block caller, must stop arm/request, and must sweep last.
                val secondAccount = DashboardAccount(api, storage, "user-1")
                val startupInRetain = CountDownLatch(1)
                val detachRetainDone = CountDownLatch(1)
                val retainOrder = Collections.synchronizedList(mutableListOf<Set<String>>())
                val narrowThreads = Collections.synchronizedList(mutableListOf<String>())
                val armCalls = AtomicInteger(0)
                val requestCalls = AtomicInteger(0)
                val callerThread = Thread.currentThread().name.substringBefore(" @")
                val firstStore = AtomicBoolean(true)
                PushRelayCoordinator.bind(
                    context = device,
                    account = secondAccount,
                    ioDispatcher = ioDispatcher,
                    storeProvider = {
                        if (!firstStore.compareAndSet(true, false)) {
                            narrowThreads += Thread.currentThread().name.substringBefore(" @")
                        }
                        store
                    },
                    retainNotifications = { _, tokens ->
                        retainOrder += tokens
                        if (tokens.isNotEmpty()) {
                            startupInRetain.countDown()
                            releaseStartupRetain.await(5, TimeUnit.SECONDS)
                        } else {
                            detachRetainDone.countDown()
                        }
                    },
                    armJobs = {
                        armCalls.incrementAndGet()
                        true
                    },
                    requestJobs = { requestCalls.incrementAndGet() },
                    isAccountActive = { true },
                )
                assertTrue(startupInRetain.await(5, TimeUnit.SECONDS))
                secondAccount.lockViews()
                assertFalse("Detach retain must wait for startup lock, not run on caller thread", detachRetainDone.count == 0L)
                releaseStartupRetain.countDown()
                assertTrue(detachRetainDone.await(5, TimeUnit.SECONDS))

                assertEquals(listOf(setOf(expectedToken), emptySet()), retainOrder)
                assertTrue(narrowThreads.isNotEmpty())
                assertTrue(narrowThreads.all { it == "relay-lock-test" && it != callerThread })
                assertEquals(0, armCalls.get())
                assertEquals(0, requestCalls.get())
            } finally {
                releaseStartupRetain.countDown()
                instanceField.set(null, previousInstance)
                pool.shutdown()
                pool.awaitTermination(5, TimeUnit.SECONDS)
            }
        }
}
