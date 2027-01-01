package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class RootWorkspaceLifecycleOwnerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()

    private class TestDevice(
        private val files: File,
        private val cache: File,
    ) : ContextWrapper(null) {
        private val backing = DeliveryPersistenceTest.Device(files)

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = files

        override fun getCacheDir(): File = cache

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences = backing.getSharedPreferences(name, mode)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun lockWorkspaceFollowsShutdownOrderAndEndSessionGuardsStale401() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val filesDir = tempFolder.newFolder("files")
                val cacheDir = tempFolder.newFolder("cache")
                val ttsDir = File(cacheDir, "listening_tts").apply { mkdirs() }
                val cachedTtsFile =
                    File(ttsDir, "tts_123e4567-e89b-12d3-a456-426614174000.mp3")
                        .apply { writeText("audio") }
                val device = TestDevice(filesDir, cacheDir)
                val accountKey = "lifecycle-account-1"
                val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
                val drafts = ComposerDraftStore(prefs)
                val state =
                    ChatState(drafts).apply {
                        logged = true
                        authGeneration = 4
                    }
                val current =
                    SessionState("s-1").apply {
                        botProfile = "alpha"
                        sessionId = "sid-1"
                    }
                state.sessions[current.key] = current
                state.currentKey = current.key

                val scope = CoroutineScope(dispatcher)
                val profiles =
                    BotProfileStore(
                        client = BotProfileClient(api.nativeGateway),
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = dispatcher,
                    )
                val sprint =
                    SprintWorkspaceController(
                        context = device,
                        api = api,
                        accountKey = accountKey,
                        scope = scope,
                        currentAuthGeneration = { state.authGeneration },
                        isLogged = { state.logged },
                    )
                val wave2 =
                    Wave2WorkspaceController(
                        context = device,
                        api = api,
                        sprint = sprint,
                        accountKey = accountKey,
                        scope = scope,
                        currentAuthGeneration = { state.authGeneration },
                        isLogged = { state.logged },
                        isProfileAllowed = { true },
                        directoryGrant = profiles::avatarGrant,
                    )
                val groups = HostedGroups(device, accountKey, api.nativeGateway::withProfile)
                val inboxState =
                    RootResultAndInboxState(
                        ownerAuthGeneration = 4,
                        currentAuthGeneration = { state.authGeneration },
                        isLogged = { state.logged },
                    )
                val events = mutableListOf<String>()
                var signOutMessage: String? = null
                var signOutCalls = 0
                val tap = ResultNoticeTap(ResultNotice(tag = "t-1", key = "r-1"))
                assertTrue(inboxState.beginNoticeIntent(tap, isGroup = false) { { true } })
                assertTrue(inboxState.openResultsHistory())
                assertTrue(inboxState.requestRooms(setOf("room-1"), minimal = false))

                val owner =
                    RootWorkspaceLifecycleOwner(
                        context = device,
                        api = api,
                        state = state,
                        wave2 = wave2,
                        sprint = sprint,
                        profiles = profiles,
                        groups = groups,
                        inboxState = inboxState,
                        saveReadingPosition = { session ->
                            events += "save:${session.key}:${state.logged}"
                            assertSame(current, session)
                            assertTrue(state.logged)
                        },
                        onSignOut = { msg ->
                            events += "signOut:${msg.orEmpty()}"
                            signOutCalls++
                            signOutMessage = msg
                        },
                        clearAssistDraft = {
                            events += "clearAssistDraft:${state.logged}"
                        },
                    )
                try {
                    profiles.refreshDirectory()
                    sprint.archivedEntries["alpha"] =
                        listOf(
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "a-1"),
                                aliases = emptySet(),
                                title = "Archived",
                                startedAt = 1L,
                                running = false,
                                archived = true,
                            ),
                        )

                    // Stale auth generation 401 must be ignored with zero teardown.
                    owner.handle401(genAtRequest = 3)
                    assertTrue(state.logged)
                    assertTrue(events.isEmpty())
                    assertEquals(0, signOutCalls)
                    assertTrue(cachedTtsFile.exists())

                    // Current auth generation 401 saves reading position while logged, then locks and signs out.
                    owner.handle401()
                    assertFalse(state.logged)
                    assertEquals(1, signOutCalls)
                    assertEquals(LOGIN_EXPIRED_MESSAGE, signOutMessage)
                    assertNull(inboxState.requestedResult)
                    assertFalse(inboxState.showResults)
                    assertNull(inboxState.openResult)
                    assertNull(inboxState.requestedPrompt)
                    assertNull(inboxState.requestedLocation)
                    assertNull(inboxState.requestedRooms)
                    assertNull(inboxState.requestedGroupAction)
                    assertNull(inboxState.requestedGroupEvent)
                    assertTrue(sprint.archivedEntries.isEmpty())
                    assertFalse(cachedTtsFile.exists())
                    assertEquals(
                        listOf(
                            "save:s-1:true",
                            "clearAssistDraft:false",
                            "signOut:$LOGIN_EXPIRED_MESSAGE",
                        ),
                        events,
                    )

                    // Repeated lock/leave after sign-out are complete no-ops.
                    var extraThenCalled = false
                    owner.lockWorkspace()
                    owner.leaveWorkspace { extraThenCalled = true }
                    assertFalse(extraThenCalled)
                    assertEquals(1, signOutCalls)
                } finally {
                    sprint.clearAll()
                    groups.close()
                    profiles.close()
                    state.appScope.cancel()
                    scope.cancel()
                }
            }
        }

    @Test
    fun creationModelsLoadsOnlyForVerifiedDefaultOwnerUnderMatchingAuth() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val device = TestDevice(tempFolder.newFolder("files2"), tempFolder.newFolder("cache2"))
                val accountKey = "lifecycle-account-2"
                val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
                val drafts = ComposerDraftStore(prefs)
                val state =
                    ChatState(drafts).apply {
                        logged = true
                        authGeneration = 9
                    }
                val scope = CoroutineScope(dispatcher)
                val profiles =
                    BotProfileStore(
                        client = BotProfileClient(api.nativeGateway),
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha", "beta")) },
                        dispatcher = dispatcher,
                    )
                val sprint =
                    SprintWorkspaceController(
                        context = device,
                        api = api,
                        accountKey = accountKey,
                        scope = scope,
                        currentAuthGeneration = { state.authGeneration },
                        isLogged = { state.logged },
                    )
                val wave2 =
                    Wave2WorkspaceController(
                        context = device,
                        api = api,
                        sprint = sprint,
                        accountKey = accountKey,
                        scope = scope,
                        currentAuthGeneration = { state.authGeneration },
                        isLogged = { state.logged },
                        isProfileAllowed = { true },
                        directoryGrant = profiles::avatarGrant,
                    )
                val groups = HostedGroups(device, accountKey, api.nativeGateway::withProfile)
                val inboxState =
                    RootResultAndInboxState(
                        ownerAuthGeneration = 9,
                        currentAuthGeneration = { state.authGeneration },
                        isLogged = { state.logged },
                    )
                val owner =
                    RootWorkspaceLifecycleOwner(
                        context = device,
                        api = api,
                        state = state,
                        wave2 = wave2,
                        sprint = sprint,
                        profiles = profiles,
                        groups = groups,
                        inboxState = inboxState,
                        saveReadingPosition = {},
                        onSignOut = {},
                        clearAssistDraft = {},
                    )
                try {
                    // Unverified directory must not trigger catalog loading.
                    owner.creationModels("alpha").load()
                    assertFalse(sprint.modelCatalogLoading["alpha"] == true)

                    profiles.refreshDirectory()
                    // Non-default Bot must not trigger catalog loading.
                    owner.creationModels("beta").load()
                    assertFalse(sprint.modelCatalogLoading["beta"] == true)

                    // Changing auth generation invalidates captured catalog loader.
                    val staleCatalog = owner.creationModels("alpha")
                    state.authGeneration = 10
                    staleCatalog.load()
                    assertFalse(sprint.modelCatalogLoading["alpha"] == true)
                } finally {
                    sprint.clearAll()
                    groups.close()
                    profiles.close()
                    state.appScope.cancel()
                    scope.cancel()
                }
            }
        }
}
