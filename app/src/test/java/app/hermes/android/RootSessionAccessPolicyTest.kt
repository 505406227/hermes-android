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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class RootSessionAccessPolicyTest {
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
    fun unboundPolicyFailsClosedAndBoundPolicyTracksDirectoryForkGroupAndReadingRules() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val device = TestDevice(tempFolder.newFolder("files"), tempFolder.newFolder("cache"))
                val accountKey = "policy-account-1"
                val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
                val drafts = ComposerDraftStore(prefs)
                val state =
                    ChatState(drafts).apply {
                        logged = true
                        authGeneration = 5
                    }
                val botPreferences = BotProfilePreferences(prefs, accountKey)
                var roster = listOf("alpha", "beta")
                var defaultProfile = "alpha"
                val profiles =
                    BotProfileStore(
                        client = BotProfileClient(api.nativeGateway),
                        loadDirectory = { NativeProfileDirectory(defaultProfile, roster) },
                        dispatcher = dispatcher,
                    )
                val groups = HostedGroups(device, accountKey, api.nativeGateway::withProfile)
                val readingPositions =
                    ChatReadingPositionStore(device.accountPreferences("readingPositions", accountKey), accountKey)
                val inputHistories = ComposerHistoryBook(device, accountKey, api)
                val scope = CoroutineScope(dispatcher)
                val sprint =
                    SprintWorkspaceController(
                        context = device,
                        api = api,
                        accountKey = accountKey,
                        scope = scope,
                        currentAuthGeneration = { state.authGeneration },
                        isLogged = { state.logged },
                    )
                val personalAccess =
                    PersonalSessionAccess(
                        prefs = device.accountPreferences("personalAccess", accountKey),
                        recoverSources = { emptySet() },
                    )
                val taskAccess = TaskAccess(api, state, profiles, sprint, personalAccess)
                try {
                    val policy =
                        RootSessionAccessPolicy(
                            state = state,
                            profiles = profiles,
                            botPreferences = botPreferences,
                            groups = groups,
                            readingPositions = readingPositions,
                            inputHistories = inputHistories,
                        )
                    val target =
                        SessionState("s-alpha").apply {
                            botProfile = "alpha"
                            sessionId = "sid-1"
                            storedSessionId = "stored-1"
                        }
                    state.sessions[target.key] = target
                    state.currentKey = target.key

                    // Before bindDirectoryOwners, directory-dependent checks fail closed.
                    assertTrue(policy.currentArchivedEntries().isEmpty())
                    assertFalse(policy.canListSessions("alpha"))
                    assertTrue(policy.isSessionDenied(target))
                    assertFalse(policy.canEditTarget(target))
                    assertTrue(policy.routes.isEmpty())
                    assertTrue(policy.verifiedRoutes.isEmpty())

                    profiles.refreshDirectory()
                    assertEquals(listOf("alpha", "beta"), policy.routes)
                    assertEquals(listOf("alpha", "beta"), policy.verifiedRoutes)
                    assertEquals("alpha", policy.nextRoute())
                    botPreferences.select("beta")
                    assertEquals("beta", policy.nextRoute())
                    assertTrue(policy.canChat("alpha"))
                    assertFalse(policy.canChat("gamma"))

                    policy.bindDirectoryOwners(sprint, personalAccess, taskAccess)
                    assertTrue(policy.canListSessions("alpha"))
                    assertFalse(policy.isSessionDenied(target))
                    assertTrue(policy.canEditTarget(target))
                    assertNotNull(policy.inputHistoryGrant(target))
                    assertNotNull(policy.inputHistoryFor(target))

                    // Directory denial hides listing while preserving display/physical reads.
                    sprint.setDirectoryDenied("alpha", true)
                    assertTrue(policy.canDisplayProfile("alpha"))
                    assertFalse(policy.canListSessions("alpha"))
                    sprint.setDirectoryDenied("alpha", false)

                    // Archived entries and fork aliases come from bound sprint state.
                    val parent =
                        DirectorySession(
                            sessionId = profileSessionKey("alpha", "parent"),
                            aliases = setOf(profileSessionKey("alpha", "parent"), profileSessionKey("alpha", "alias")),
                            title = "Parent",
                            startedAt = 1L,
                            running = false,
                            storedSessionId = profileSessionKey("alpha", "parent"),
                        )
                    val child =
                        DirectorySession(
                            sessionId = profileSessionKey("alpha", "child"),
                            aliases = setOf(profileSessionKey("alpha", "child"), profileSessionKey("alpha", "parent")),
                            title = "Child",
                            startedAt = 2L,
                            running = false,
                            storedSessionId = profileSessionKey("alpha", "child"),
                            branchedFrom = profileSessionKey("alpha", "parent"),
                            archived = true,
                        )
                    state.directory = SessionDirectory(stored = listOf(parent))
                    sprint.archivedEntries["alpha"] = listOf(child)
                    assertEquals(listOf(child), policy.currentArchivedEntries().toList())
                    val childKey = profileSessionKey("alpha", "child")
                    assertTrue(childKey in policy.currentForkChildKeys())
                    assertEquals(
                        setOf(profileSessionKey("alpha", "parent")),
                        policy.currentForkParentMap()[childKey],
                    )
                    assertEquals(setOf("parent", "alias"), policy.sessionAliases("alpha", "parent"))
                    assertEquals(setOf("child"), policy.sessionAliases("alpha", "child"))

                    val crossed =
                        SessionState("crossed").apply {
                            botProfile = "alpha"
                            sessionId = "child"
                            storedSessionId = "parent"
                        }
                    assertTrue(policy.crossesForkBoundary(crossed))
                    assertFalse(policy.canEditTarget(crossed))

                    // Minimal mode disables input history without blocking chat editing.
                    botPreferences.setUsageMode(UsageMode.Minimal)
                    assertNull(policy.inputHistoryGrant(target))
                    assertNull(policy.inputHistoryFor(target))
                    botPreferences.setUsageMode(UsageMode.Standard)
                    assertNotNull(policy.inputHistoryGrant(target))

                    // Room slots on composer require readable non-empty rooms and disable input history.
                    val room =
                        HostedGroupRoom(
                            profile = "alpha",
                            id = "room-1",
                            name = "Team",
                            members = listOf(HostedGroupMember("alpha")),
                            created = true,
                            updatedAt = 1L,
                        )
                    state.composer.bindDraft(drafts, "draft-room")
                    groups.bind("draft-room", room)
                    state.currentKey = state.composer.key
                    assertEquals("draft-room", policy.roomSlot(state.composer))
                    assertNull(policy.inputHistoryGrant(state.composer))
                    assertTrue(policy.canEditTarget(state.composer))
                    groups.bind("draft-room", room.copy(members = emptyList()))
                    assertFalse(policy.canEditTarget(state.composer))
                    state.currentKey = target.key

                    // Reading position save/hydrate/touch delegates cleanly through the policy.
                    val savedPos =
                        ChatReadingPosition(
                            listOf(ReadingMark(ReadingRow("assistant", 11L, null, 11L), null, 0, 80)),
                            scroll = 64,
                        )
                    target.readingPosition = savedPos
                    policy.saveReadingPositionNow(target)
                    target.readingPosition = null
                    policy.hydrateReadingPosition(target, touch = false)
                    assertEquals(savedPos, target.readingPosition)
                    policy.touchReadingPosition(target)

                    // Revoking alpha from roster clears verified display & edit permissions.
                    roster = listOf("beta")
                    defaultProfile = "beta"
                    profiles.refreshDirectory()
                    assertFalse(policy.canDisplayProfile("alpha"))
                    assertFalse(policy.canEditTarget(target))
                    assertNull(policy.inputHistoryGrant(target))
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
