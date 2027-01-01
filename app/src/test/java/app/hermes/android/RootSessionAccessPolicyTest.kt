package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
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
        private val onGetAll: (String) -> Unit = {},
        private val onCommit: (String) -> Unit = {},
    ) : ContextWrapper(null) {
        private val backing = DeliveryPersistenceTest.Device(files)

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = files

        override fun getCacheDir(): File = cache

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences =
            RecordingPrefs(
                delegate = backing.getSharedPreferences(name, mode),
                onGetAll = { onGetAll(name) },
                onCommit = { onCommit(name) },
            )
    }

    private class RecordingPrefs(
        private val delegate: SharedPreferences,
        private val onGetAll: () -> Unit = {},
        private val onCommit: () -> Unit = {},
    ) : SharedPreferences by delegate {
        override fun getAll(): MutableMap<String, *> {
            onGetAll()
            return delegate.all
        }

        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            return object : SharedPreferences.Editor by editor {
                override fun commit(): Boolean {
                    onCommit()
                    return editor.commit()
                }
            }
        }
    }

    private object EmptySearchDb : SessionSearchDb {
        private val emptyCursor =
            object : SearchRowCursor {
                override val columnCount: Int = 0
                override val position: Int = -1

                override fun moveToFirst(): Boolean = false

                override fun moveToNext(): Boolean = false

                override fun isNull(columnIndex: Int): Boolean = true

                override fun getString(columnIndex: Int): String = ""

                override fun getInt(columnIndex: Int): Int = 0

                override fun getLong(columnIndex: Int): Long = 0L

                override fun close() = Unit
            }

        override fun rawQuery(
            sql: String,
            selectionArgs: Array<String>?,
        ): SearchRowCursor = emptyCursor

        override fun delete(
            table: String,
            whereClause: String?,
            whereArgs: Array<String>?,
        ): Int = 0

        override fun replaceOrThrow(
            table: String,
            values: Map<String, Any?>,
        ) = Unit

        override fun execSQL(
            sql: String,
            bindArgs: Array<Any>,
        ) = Unit

        override fun beginTransaction() = Unit

        override fun setTransactionSuccessful() = Unit

        override fun endTransaction() = Unit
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

    @Test
    fun preBindForkHelpersIncludeArchivedEntriesWhilePolicyStaysFailClosed() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val device = TestDevice(tempFolder.newFolder("fork-files"), tempFolder.newFolder("fork-cache"))
                val accountKey = "policy-account-fork"
                val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
                val state =
                    ChatState(ComposerDraftStore(prefs)).apply {
                        logged = true
                        authGeneration = 7
                    }
                val botPreferences = BotProfilePreferences(prefs, accountKey)
                val profiles =
                    BotProfileStore(
                        client = BotProfileClient(api.nativeGateway),
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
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
                try {
                    profiles.refreshDirectory()
                    val parentKey = profileSessionKey("alpha", "parent")
                    val childKey = profileSessionKey("alpha", "child")
                    val parent =
                        DirectorySession(
                            sessionId = parentKey,
                            aliases = setOf(parentKey),
                            title = "Parent",
                            startedAt = 1L,
                            running = false,
                            storedSessionId = parentKey,
                        )
                    val archivedChild =
                        DirectorySession(
                            sessionId = childKey,
                            aliases = setOf(childKey, parentKey),
                            title = "Archived Child",
                            startedAt = 2L,
                            running = false,
                            storedSessionId = childKey,
                            branchedFrom = parentKey,
                            archived = true,
                        )
                    state.directory = SessionDirectory(stored = listOf(parent))
                    sprint.archivedEntries["alpha"] = listOf(archivedChild)

                    val target =
                        SessionState("s-fork").apply {
                            botProfile = "alpha"
                            sessionId = "parent"
                            storedSessionId = "parent"
                        }
                    val policy =
                        RootSessionAccessPolicy(
                            state = state,
                            profiles = profiles,
                            botPreferences = botPreferences,
                            groups = groups,
                            readingPositions = readingPositions,
                            inputHistories = inputHistories,
                        )

                    // Pure helpers see sprint.archivedEntries before bindDirectoryOwners.
                    assertTrue(childKey in forkChildKeysFor(state, sprint))
                    assertEquals(setOf(parentKey), forkParentMapFor(state, sprint)[childKey])
                    assertFalse(childKey in policy.currentForkChildKeys())
                    assertNull(policy.currentForkParentMap()[childKey])

                    // Policy itself remains strictly all-or-nothing fail-closed until bound.
                    assertTrue(policy.currentArchivedEntries().isEmpty())
                    assertFalse(policy.canListSessions("alpha"))
                    assertTrue(policy.isSessionDenied(target))
                    assertTrue(policy.isStartupHandoffSessionDenied(target))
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
    fun startupHandoffDenialAndIdentityCheckedUnbindEnforceAllGuards() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val device = TestDevice(tempFolder.newFolder("handoff-files"), tempFolder.newFolder("handoff-cache"))
                val accountKey = "policy-account-handoff"
                val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
                val drafts = ComposerDraftStore(prefs)
                val state =
                    ChatState(drafts).apply {
                        logged = true
                        authGeneration = 9
                    }
                val botPreferences = BotProfilePreferences(prefs, accountKey)
                val profiles =
                    BotProfileStore(
                        client = BotProfileClient(api.nativeGateway),
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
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
                val otherSprint =
                    SprintWorkspaceController(
                        context = device,
                        api = api,
                        accountKey = accountKey,
                        scope = scope,
                        currentAuthGeneration = { state.authGeneration },
                        isLogged = { state.logged },
                    )
                val pendingKey = profileSessionKey("alpha", "pending-sid")
                val personalPrefs = device.accountPreferences("personalAccess", accountKey)
                assertTrue(personalPrefs.edit().putStringSet("pending", setOf(pendingKey)).commit())
                val personalAccess =
                    PersonalSessionAccess(
                        prefs = personalPrefs,
                        recoverSources = { emptySet() },
                    )
                val otherPersonalAccess =
                    PersonalSessionAccess(
                        prefs = device.accountPreferences("personalAccess-other", accountKey),
                        recoverSources = { emptySet() },
                    )
                val taskAccess = TaskAccess(api, state, profiles, sprint, personalAccess)
                val otherTaskAccess = TaskAccess(api, state, profiles, sprint, personalAccess)
                try {
                    profiles.refreshDirectory()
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
                        SessionState("s-handoff").apply {
                            botProfile = "alpha"
                            sessionId = "clean-sid"
                            storedSessionId = "clean-sid"
                        }
                    state.sessions[target.key] = target
                    state.currentKey = target.key

                    // Unbound fails closed.
                    assertTrue(policy.isStartupHandoffSessionDenied(target))

                    policy.bindDirectoryOwners(sprint, personalAccess, taskAccess)
                    assertFalse(policy.isSessionDenied(target))
                    assertFalse(policy.isStartupHandoffSessionDenied(target))

                    // previewUnavailable -> isSessionDenied -> denied.
                    target.previewUnavailable = true
                    assertTrue(policy.isSessionDenied(target))
                    assertTrue(policy.isStartupHandoffSessionDenied(target))
                    target.previewUnavailable = false
                    assertFalse(policy.isStartupHandoffSessionDenied(target))

                    // personalAccess.pending denies handoff even when recovering == false (isSessionDenied == false).
                    target.storedSessionId = "pending-sid"
                    assertFalse(policy.isSessionDenied(target))
                    assertTrue(policy.isStartupHandoffSessionDenied(target))
                    target.storedSessionId = "clean-sid"
                    assertFalse(policy.isStartupHandoffSessionDenied(target))

                    // taskAccess.sessionHidden denies handoff.
                    sprint.markPhysicalSessionDenied(profileSessionKey("alpha", "hidden-sid"))
                    target.storedSessionId = "hidden-sid"
                    assertTrue(taskAccess.sessionHidden("alpha", "hidden-sid"))
                    assertTrue(policy.isStartupHandoffSessionDenied(target))
                    target.storedSessionId = "clean-sid"
                    assertFalse(policy.isStartupHandoffSessionDenied(target))

                    // Bound group room on composer slot denies handoff even while composer is not denied.
                    val room =
                        HostedGroupRoom(
                            profile = "alpha",
                            id = "room-handoff",
                            name = "Team",
                            members = listOf(HostedGroupMember("alpha")),
                            created = true,
                            updatedAt = 1L,
                        )
                    state.composer.botProfile = "alpha"
                    state.composer.bindDraft(drafts, "draft-room-handoff")
                    groups.bind("draft-room-handoff", room)
                    state.currentKey = state.composer.key
                    assertFalse(policy.isSessionDenied(state.composer))
                    assertTrue(policy.isStartupHandoffSessionDenied(state.composer))
                    state.currentKey = target.key

                    // Mismatched unbind calls must NOT clear currently bound owners.
                    policy.unbindDirectoryOwners(otherSprint, personalAccess, taskAccess)
                    policy.unbindDirectoryOwners(sprint, otherPersonalAccess, taskAccess)
                    policy.unbindDirectoryOwners(sprint, personalAccess, otherTaskAccess)
                    assertTrue(policy.canListSessions("alpha"))
                    assertFalse(policy.isSessionDenied(target))
                    assertFalse(policy.isStartupHandoffSessionDenied(target))

                    // Exact matching triad clears owners and returns policy to fail-closed.
                    policy.unbindDirectoryOwners(sprint, personalAccess, taskAccess)
                    assertFalse(policy.canListSessions("alpha"))
                    assertTrue(policy.isSessionDenied(target))
                    assertTrue(policy.isStartupHandoffSessionDenied(target))
                    assertTrue(policy.currentArchivedEntries().isEmpty())
                } finally {
                    otherSprint.clearAll()
                    sprint.clearAll()
                    groups.close()
                    profiles.close()
                    state.appScope.cancel()
                    scope.cancel()
                }
            }
        }

    @Test
    fun revokeUnauthorizedProfileStateRunsInExactOrderAndBotProfileStoreClearsHookOnClose() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val events = mutableListOf<String>()
                var recordEvents = false
                var inputReadRecorded = false
                val device =
                    TestDevice(
                        files = tempFolder.newFolder("revoke-files"),
                        cache = tempFolder.newFolder("revoke-cache"),
                        onGetAll = { name ->
                            if (recordEvents &&
                                !inputReadRecorded &&
                                name.startsWith("mo.cross_device_input_history.")
                            ) {
                                inputReadRecorded = true
                                events += "inputHistories"
                            }
                        },
                    )
                val accountKey = "policy-account-revoke"
                val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
                val state =
                    ChatState(ComposerDraftStore(prefs)).apply {
                        logged = true
                        authGeneration = 11
                    }
                val revokedSession =
                    SessionState("s-revoked").apply {
                        botProfile = "alpha"
                        sessionId = "sid-revoked"
                        subagentWatchJob =
                            Job().apply {
                                invokeOnCompletion {
                                    if (recordEvents) events += "holdUnauthorizedQueues"
                                }
                            }
                    }
                state.sessions[revokedSession.key] = revokedSession
                val localSearch =
                    LocalSessionSearch.forTestingDatabase(
                        db = EmptySearchDb,
                        owner = accountKey,
                        beforeUse = { if (recordEvents) events += "localSearch" },
                    )
                val profiles =
                    BotProfileStore(
                        client = BotProfileClient(api.nativeGateway),
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha", "beta")) },
                        dispatcher = dispatcher,
                    )
                val inputHistories = ComposerHistoryBook(device, accountKey, api)
                val rawGroupPrefs = device.getSharedPreferences("group-presets", Context.MODE_PRIVATE)
                val presetKey = botPreferencePrefix(accountKey) + "groupPresets"
                val seededPresets = JSONArray(listOf(GroupPreset("Team", listOf("alpha", "beta")).toJson())).toString()
                assertTrue(rawGroupPrefs.edit().putString(presetKey, seededPresets).commit())
                val groupPresets =
                    GroupPresets(
                        RecordingPrefs(
                            delegate = rawGroupPrefs,
                            onCommit = { if (recordEvents) events += "groupPresets" },
                        ),
                        accountKey,
                    )
                val rawTemplatePrefs = device.getSharedPreferences("templates", Context.MODE_PRIVATE)
                val templates =
                    TaskTemplateStore(
                        RecordingPrefs(
                            delegate = rawTemplatePrefs,
                            onCommit = { if (recordEvents) events += "templates" },
                        ),
                    )
                assertTrue(
                    templates.save(
                        TaskTemplate(
                            id = "tpl-alpha",
                            name = "Alpha",
                            body = "hello",
                            profile = "alpha",
                            room = null,
                            session = null,
                        ),
                    ),
                )
                try {
                    val hookCalls = mutableListOf<Set<String>>()
                    // Before binding, revokeHistory is a safe no-op.
                    profiles.revokeHistory(setOf("beta"))
                    assertTrue(hookCalls.isEmpty())

                    profiles.bindHistoryRevocation { allowed ->
                        hookCalls += allowed
                        if (recordEvents) events += "history"
                    }
                    recordEvents = true
                    revokeUnauthorizedProfileState(
                        allowed = setOf("beta"),
                        state = state,
                        localSearch = localSearch,
                        profiles = profiles,
                        inputHistories = inputHistories,
                        groupPresets = groupPresets,
                        templates = templates,
                    )
                    recordEvents = false

                    assertEquals(
                        listOf(
                            "holdUnauthorizedQueues",
                            "localSearch",
                            "history",
                            "inputHistories",
                            "groupPresets",
                            "templates",
                        ),
                        events,
                    )
                    assertEquals(listOf(setOf("beta")), hookCalls)
                    assertTrue("alpha" in groupPresets.templates.single().detached)
                    assertTrue(templates.entries.single().ownerRetired)

                    // Nullable profiles safely skips step 3 while executing the remaining steps.
                    events.clear()
                    inputReadRecorded = false
                    val secondSession =
                        SessionState("s-revoked-2").apply {
                            botProfile = "gamma"
                            subagentWatchJob =
                                Job().apply {
                                    invokeOnCompletion {
                                        if (recordEvents) events += "holdUnauthorizedQueues"
                                    }
                                }
                        }
                    state.sessions[secondSession.key] = secondSession
                    recordEvents = true
                    revokeUnauthorizedProfileState(
                        allowed = setOf("beta"),
                        state = state,
                        localSearch = localSearch,
                        profiles = null,
                        inputHistories = inputHistories,
                        groupPresets = groupPresets,
                        templates = templates,
                    )
                    recordEvents = false
                    assertEquals(listOf("holdUnauthorizedQueues", "localSearch", "inputHistories"), events)
                    assertEquals(listOf(setOf("beta")), hookCalls)

                    // Rebinding null and calling close() both clear the history revocation hook.
                    profiles.bindHistoryRevocation(null)
                    profiles.revokeHistory(setOf("only-one"))
                    assertEquals(listOf(setOf("beta")), hookCalls)

                    profiles.bindHistoryRevocation { hookCalls += it }
                    profiles.revokeHistory(setOf("gamma"))
                    assertEquals(listOf(setOf("beta"), setOf("gamma")), hookCalls)

                    profiles.close()
                    profiles.revokeHistory(emptySet())
                    assertEquals(listOf(setOf("beta"), setOf("gamma")), hookCalls)
                } finally {
                    profiles.close()
                    state.appScope.cancel()
                }
            }
        }
}
