package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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

@OptIn(ExperimentalCoroutinesApi::class)
class RootMessageFeedHostTest {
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

    private fun feedRow(
        key: String,
        profile: String = "alpha",
        status: MessageStatus = MessageStatus.Idle,
        running: Boolean = false,
        unread: Int = 0,
        archived: Boolean = false,
        pendingApproval: Boolean = false,
    ): MessageFeedRow =
        MessageFeedRow(
            item =
                SessionSidebarItem(
                    key = key,
                    title = key,
                    status = null,
                    selected = false,
                    lastActiveAt = 10L,
                    onSelect = {},
                    profileName = profile,
                    cloudArchived = archived,
                    hasPendingApproval = pendingApproval,
                ),
            summary = MessageSummary(preview = "", time = 10L, unread = unread, status = status),
            shelf = if (archived) SessionShelf.Archived else null,
            running = running,
        )

    private fun sampleListing(
        profile: String,
        id: String,
        name: String = "Project",
        directories: List<String> = emptyList(),
        description: String = "",
        previewIds: Set<String> = emptySet(),
        count: Int? = 2,
    ): ProjectListing =
        ProjectListing(
            project =
                MobileProject(
                    profile = profile,
                    id = id,
                    name = name,
                    archived = false,
                    description = description,
                    directories = directories,
                ),
            previewIds = previewIds,
            count = count,
        )

    private fun summary(
        name: String,
        displayName: String,
        title: String = "",
    ): BotProfileSummary =
        BotProfileSummary(
            name = name,
            displayName = displayName,
            title = title,
            hasAvatar = false,
            revision = 1L,
            botMetadata = null,
        )

    @Test
    fun shouldPullArchivedDirectoryOnlyWhenMissingResultOrErrorPresent() {
        assertTrue(shouldPullArchivedDirectory(SessionDirectory(stored = null, error = null)))
        assertTrue(shouldPullArchivedDirectory(SessionDirectory(stored = emptyList(), error = "boom")))
        assertFalse(shouldPullArchivedDirectory(SessionDirectory(stored = emptyList(), error = null)))
        assertFalse(shouldPullArchivedDirectory(SessionDirectory(stored = listOf(), loading = true, error = null)))
    }

    @Test
    fun filterRunningFeedRowsExcludesWaitingAndArchivedRows() {
        val working = feedRow("working", status = MessageStatus.Working)
        val activeIdle = feedRow("active", status = MessageStatus.Idle, running = true)
        val waiting = feedRow("waiting", status = MessageStatus.Waiting, running = true)
        val archived = feedRow("archived", status = MessageStatus.Working, running = true, archived = true)
        val approval = feedRow("approval", status = MessageStatus.Idle, pendingApproval = true)
        val idle = feedRow("idle", status = MessageStatus.Idle)

        val result = filterRunningFeedRows(listOf(working, activeIdle, waiting, archived, approval, idle))
        assertEquals(listOf(working, activeIdle, approval), result)
    }

    @Test
    fun canOpenOrCreateGroupRequiresVerifiedProfileAndHostOrReadAccess() =
        runTest(dispatcher) {
            val device = TestDevice(tempFolder.newFolder("files"), tempFolder.newFolder("cache"))
            val scope = CoroutineScope(dispatcher)
            withDashboardTestApi { _, api ->
                val profiles =
                    BotProfileStore(
                        client = BotProfileClient { _, _, _ -> JSONObject() },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        cache = null,
                        dispatcher = dispatcher,
                    )
                val groups = HostedGroups(device, "group-acct", api.nativeGateway::withProfile)
                val createdAlpha =
                    HostedGroupRoom(
                        profile = "alpha",
                        id = "room-1",
                        name = "Alpha Room",
                        members = emptyList(),
                        created = true,
                        updatedAt = 1L,
                    )
                val uncreatedAlpha = createdAlpha.copy(id = "draft-1", created = false)
                val createdBeta = createdAlpha.copy(profile = "beta", id = "room-2")
                try {
                    // Unverified directory always denies.
                    assertFalse(canOpenOrCreateGroup(createdAlpha, profiles, groups))

                    profiles.refreshDirectory()
                    assertTrue(canOpenOrCreateGroup(createdAlpha, profiles, groups))
                    assertFalse(canOpenOrCreateGroup(createdBeta, profiles, groups))
                    // Uncreated room requires canCreateAsHost capability.
                    assertFalse(canOpenOrCreateGroup(uncreatedAlpha, profiles, groups))

                    groups.retainProfiles(emptySet())
                    assertFalse(canOpenOrCreateGroup(createdAlpha, profiles, groups))
                } finally {
                    groups.close()
                    profiles.close()
                    scope.cancel()
                }
            }
        }

    @Test
    fun buildDrawerGroupItemsFiltersUnauthorizedRoomsAndCapturesRevocation() =
        runTest(dispatcher) {
            val device = TestDevice(tempFolder.newFolder("files"), tempFolder.newFolder("cache"))
            withDashboardTestApi { _, api ->
                val groups = HostedGroups(device, "drawer-groups", api.nativeGateway::withProfile)
                val roomIdle =
                    HostedGroupRoom(
                        profile = "alpha",
                        id = "r-idle",
                        name = "Idle Room",
                        members = emptyList(),
                        created = false,
                        updatedAt = 20L,
                    )
                val roomNeedsAction =
                    HostedGroupRoom(
                        profile = "alpha",
                        id = "r-wait",
                        name = "Action Room",
                        members = emptyList(),
                        created = false,
                        updatedAt = 30L,
                        needsAction = true,
                    )
                val roomHidden =
                    HostedGroupRoom(
                        profile = "beta",
                        id = "r-beta",
                        name = "Beta Room",
                        members = emptyList(),
                        created = false,
                        updatedAt = 40L,
                    )
                try {
                    groups.bind(roomIdle.key, roomIdle)
                    groups.bind(roomNeedsAction.key, roomNeedsAction)
                    groups.bind(roomHidden.key, roomHidden)

                    val opened = mutableListOf<String>()
                    val items =
                        buildDrawerGroupItems(
                            groups = groups,
                            currentRoom = roomNeedsAction,
                            canDisplayProfile = { it == "alpha" },
                            openRoom = {
                                opened += it.key
                                true
                            },
                        )

                    assertEquals(listOf(roomNeedsAction.key, roomIdle.key), items.map { it.key })
                    assertTrue(items[0].selected)
                    assertEquals(SessionDisplayStatus.NeedsConfirmation.label, items[0].status)
                    assertEquals(SessionDisplayStatus.NeedsConfirmation, items[0].displayStatus)
                    assertFalse(items[1].selected)
                    assertEquals("群聊", items[1].status)
                    assertEquals(SessionDisplayStatus.Idle, items[1].displayStatus)

                    items[0].onSelect()
                    assertEquals(listOf(roomNeedsAction.key), opened)
                    assertTrue(
                        items[0].nonHistoryTarget?.matches(items[0], roomNeedsAction.profile) { _, _ -> false } == true,
                    )

                    // Revoking profile permission invalidates the captured nonHistoryTarget guard.
                    groups.retainProfiles(emptySet())
                    assertFalse(
                        items[0].nonHistoryTarget?.matches(items[0], roomNeedsAction.profile) { _, _ -> false } == true,
                    )
                } finally {
                    groups.close()
                }
            }
        }

    @Test
    fun buildDrawerProjectItemsReflectsLiveSnapshotStateMapMutationAndQualifiesIds() =
        runTest(dispatcher) {
            val device = TestDevice(tempFolder.newFolder("files"), tempFolder.newFolder("cache"))
            val scope = CoroutineScope(dispatcher)
            val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
            val state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
            val navigation = MobileNavigation(HomePage.Chat)
            withDashboardTestApi { _, api ->
                val profiles =
                    BotProfileStore(
                        client = BotProfileClient { _, _, _ -> JSONObject() },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        cache = null,
                        dispatcher = dispatcher,
                    )
                val sprint =
                    SprintWorkspaceController(
                        context = device,
                        api = api,
                        accountKey = "proj-acct",
                        scope = scope,
                        currentAuthGeneration = { state.authGeneration },
                        isLogged = { state.logged },
                    )
                val personalAccess =
                    PersonalSessionAccess(
                        prefs = device.accountPreferences("personalAccess", "proj-acct"),
                        recoverSources = { emptySet() },
                    )
                val taskAccess = TaskAccess(api, state, profiles, sprint, personalAccess)
                try {
                    profiles.refreshDirectory()
                    val liveSummaries = mutableStateMapOf("alpha" to summary("alpha", "First Label"))
                    val entries =
                        listOf(
                            sampleListing(
                                profile = "alpha",
                                id = "p1",
                                name = "Docs",
                                directories = listOf("/docs"),
                                description = "Fallback",
                                previewIds = setOf("sid-1", "beta:sid-2"),
                                count = 5,
                            ),
                            sampleListing(
                                profile = "gamma",
                                id = "p2",
                                name = "Notes",
                                description = "From description",
                            ),
                        )

                    val before = buildDrawerProjectItems(entries, liveSummaries, taskAccess, navigation)
                    assertEquals("First Label", before[0].botLabel)
                    assertEquals("/docs", before[0].subtitle)
                    assertEquals(
                        setOf(profileSessionKey("alpha", "sid-1"), "beta:sid-2"),
                        before[0].sessionIds,
                    )
                    assertEquals("gamma", before[1].botLabel)
                    assertEquals("From description", before[1].subtitle)

                    // Mutating the same SnapshotStateMap instance must immediately yield the new label.
                    liveSummaries["alpha"] = summary("alpha", "First Label", title = "Renamed Label")
                    val after = buildDrawerProjectItems(entries, liveSummaries, taskAccess, navigation)
                    assertEquals("Renamed Label", after[0].botLabel)

                    // Opening an unauthorized project opens Projects without staging a DirectedProject.
                    after[1].onOpenProject?.invoke()
                    assertEquals(HomePage.Projects, navigation.page)
                    assertNull(navigation.requestedProject)

                    // Opening an authorized project stages the matching DirectedProject and opens Projects.
                    navigation.page = HomePage.Chat
                    after[0].onOpenProject?.invoke()
                    assertEquals(HomePage.Projects, navigation.page)
                    assertEquals(entries[0], navigation.requestedProject?.listing)
                } finally {
                    profiles.close()
                    state.appScope.cancel()
                    scope.cancel()
                }
            }
        }

    @Test
    fun buildDrawerUnreadRowsAndPendingActivityCountAggregateLiveState() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val markers = MessageReadState(prefs, "unread-owner")
        val rowA = feedRow("a", unread = 0)
        val rowB = feedRow("b", unread = 3)
        markers.mark(rowA.key, true)

        val rows = buildDrawerUnreadRows(listOf(rowA, rowB), markers)
        assertEquals(setOf(rowA.key), rows.getValue(rowA.key).marks)
        assertEquals(1, rows.getValue(rowA.key).count)
        assertTrue(rows.getValue(rowB.key).marks.isEmpty())

        val subject = MobileGrantSubject("https://example.test", "acct", "dev", "alpha")
        val handoffs =
            listOf(
                ForegroundHandoffItem(subject, sessionEpoch = 1L, count = 2, nextExpiryWallMs = 100L, revision = 1L),
                ForegroundHandoffItem(subject, sessionEpoch = 2L, count = 4, nextExpiryWallMs = 200L, revision = 2L),
            )
        assertEquals(11, drawerPendingActivityCount(inboxCount = 2, unreadResultCount = 3, mobileHandoffs = handoffs))
    }

    @Test
    fun feedControllerCommandsAndGettersDelegateLiveProjections() =
        runTest(dispatcher) {
            val device = TestDevice(tempFolder.newFolder("files"), tempFolder.newFolder("cache"))
            val scope = CoroutineScope(dispatcher)
            val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
            val state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
            val markers = MessageReadState(prefs, "ctrl-owner")
            val organization = SessionOrganization(prefs)
            val archives = ArchiveChanges()
            val reads =
                ConversationReads(
                    store = ResultInboxStore.get(device, "ctrl-owner"),
                    markers = markers,
                    active = { true },
                )
            withDashboardTestApi { _, api ->
                val sprint =
                    SprintWorkspaceController(
                        context = device,
                        api = api,
                        accountKey = "ctrl-owner",
                        scope = scope,
                        currentAuthGeneration = { state.authGeneration },
                        isLogged = { state.logged },
                    )
                var deliveries = 2
                val working = feedRow("w", status = MessageStatus.Working)
                val waiting = feedRow("wait", status = MessageStatus.Waiting, running = true)
                val controller =
                    RootMessageFeedController(
                        botFilterOptions = emptyList(),
                        archivedIndex = SessionIdentityIndex.from(SessionDirectory(), emptyList(), emptyList()),
                        cloudArchivedItems = emptyList(),
                        shelves =
                            ShelfActions(
                                history = archives,
                                organization = organization,
                                sprint = sprint,
                                auth = 1,
                                grant = { 1L },
                                allowed = { true },
                                directoryIssue = { null },
                                changed = {},
                                onUnauthorized = {},
                            ),
                        editRows = SessionEditRows(state, emptyMap(), emptyList()) { true },
                        sidebarMutations = SidebarMutationCallbacks(),
                        currentServerOriginKey = api.origin.toString(),
                        savedSidebarServers = emptyList(),
                        currentInstanceName = "Primary",
                        switcher = ServerSwitcher(emptyList(), {}, {}),
                        pendingApprovalSessionKeys = emptySet(),
                        runningQualifiedIds = emptySet(),
                        feed = listOf(working, waiting),
                        totals = UnreadSnapshot(),
                        conversations =
                            HomeConversationActions(
                                reads = reads,
                                open = {},
                                stop = { _, _ -> },
                                settings = {},
                                chooseBranch = {},
                                onVisible = {},
                            ),
                        openLocal = {},
                        openDirect = {},
                        openRoom = { false },
                        openMessage = {},
                        uiAuth = state.authGeneration,
                        directory = SessionDirectory(),
                        currentRoom = null,
                        forkLinks = emptyList(),
                        supportsCloudArchive = false,
                        supportsExternalChannelsToggle = false,
                        isOffline = false,
                        cloudArchivedLoading = false,
                        checkingProfiles = false,
                        currentServerHealth = null,
                        currentServerHealthCheck = ServerCheck(),
                        deliveriesCountProvider = { deliveries },
                        pullDirectory = {},
                        loadArchivedIfNeeded = {},
                        retryProfilesDirectory = {},
                        setDrawerDirectoryOpen = {},
                        updateVisibleSessions = {},
                        refreshServerHealth = {},
                        refreshDirectoryAndHealth = {},
                        localSnapshot = { UnreadSnapshot() },
                        onUnauthorized = {},
                        batchAccess =
                            SessionBatchAccess(
                                controller =
                                    api.sessionControl(
                                        accountKey = "ctrl-owner",
                                        capabilityCache = GatewayCapabilityCache(),
                                        writeCoordinator = SessionWriteCoordinator(),
                                    ),
                                owner = { null },
                                retains = { _, _ -> false },
                                blocked = { _, _, _, _ -> null },
                                route = { 0L },
                                permitted = { _, _, _ -> false },
                                changed = {},
                                deleted = { _, _ -> },
                                unauthorized = {},
                            ),
                    )
                try {
                    assertEquals(listOf(working), controller.runningRows)
                    assertEquals(2, controller.deliveriesCount)
                    deliveries = 7
                    assertEquals(7, controller.deliveriesCount)
                } finally {
                    state.appScope.cancel()
                    scope.cancel()
                }
            }
        }
}
