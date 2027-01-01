package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files

class SessionQueryScopeTest {
    @Test
    fun aSearchCannotSatisfySeparateTermsFromParentAndChildOrCollapseTheirEqualTitles() =
        runBlocking {
            val root = profileSessionKey("alpha", "root")
            val tip = profileSessionKey("alpha", "tip")
            val parent = DirectorySession(root, setOf(root, tip), "shared", 10L, false)
            val child = parent.copy(storedSessionId = tip, lastActiveAt = 30L)
            val db = FakeSessionSearchDb()
            db.addSession(parent)
            db.addSession(child)
            db.addBody(root, "server:1", 1L, "user", 11L, "morning")
            db.addBody(tip, "server:2", 2L, "assistant", 22L, "evening")
            val local = LocalSessionSearch.forTestingDatabase(db, owner = "acct-1")
            val linked = setOf(tip)
            assertEquals(2, local.search("morning evening").size)
            assertTrue(local.search("morning evening", linked).isEmpty())
            assertEquals(1, local.search("shared").size)
            assertEquals(setOf(root, tip), local.search("shared", linked).map { it.entry.storedSessionId }.toSet())
            assertEquals(2L, local.search("evening", linked).single().messageId)
            assertEquals(2, local.search("morning evening", setOf(profileSessionKey("beta", "tip"))).size)
        }

    @Test
    fun aLocalMessageNeedsItsPhysicalSourceAndEveryUnresolvedAliasOnItsBranch() {
        val root = profileSessionKey("alpha", "root")
        val tip = profileSessionKey("alpha", "tip")
        val older = profileSessionKey("alpha", "older")
        val foreign = profileSessionKey("beta", "tip")
        val raw = DirectorySession(root, setOf(root, tip, older), "shared", 10L, false, storedSessionId = tip)
        val index = SessionIdentityIndex.from(SessionDirectory(), forkLinks = listOf(SessionForkLink(root, tip, "Old", "Branch")))
        val source = SessionSearchSourceRow("account", tip, "server:7")
        val hit = LocalSessionSearchHit(raw, "match", 7L, source)
        assertTrue(hit.canReadPhysicalHit(index) { it != "root" })
        assertFalse(hit.canReadPhysicalHit(index) { it != "tip" })
        assertFalse(hit.canReadPhysicalHit(index) { it != "older" })
        assertFalse(hit.canReadPhysicalHit(null) { it != "root" })
        assertFalse(hit.copy(source = source.copy(storedId = root)).canReadPhysicalHit(index) { true })
        assertFalse(hit.copy(entry = raw.copy(aliases = raw.aliases + foreign)).canReadPhysicalHit(index) { true })
        assertNull(hit.copy(entry = raw.copy(aliases = raw.aliases + foreign)).physicalBranchAccessKeys(index))

        // Confirmed fork tip excludes denied parent root while still enforcing unresolved aliases and permanent revocation.
        val tempDir = Files.createTempDirectory("session-query-branch").toFile()
        try {
            val origin = "https://example.invalid/".toHttpUrl()
            val client = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
            val auth =
                HermesNativeAuth(
                    origin,
                    client,
                    object : NativeCredentialStore {
                        override fun read() = NativeCredentials("test", "fixture", 4_000_000_000L, "reader")

                        override fun write(credentials: NativeCredentials?) = error("No write")
                    },
                )
            val api = Api(origin, client, auth)
            val profiles =
                BotProfileStore(
                    BotProfileClient { _, _, _ -> error("No profile requests") },
                    loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                    dispatcher = Dispatchers.Unconfined,
                )
            val state = ChatState(ComposerDraftStore(DeliveryPersistenceTest.Device(tempDir))).apply { logged = true }
            val sprint =
                SprintWorkspaceController(
                    OfflineComposerFixture(),
                    api,
                    "acct",
                    state.appScope,
                    { state.authGeneration },
                    { state.logged },
                )
            try {
                runBlocking { profiles.refreshDirectory() }
                val access = TaskAccess(api, state, profiles, sprint)
                val owner = requireNotNull(access.owner("alpha"))
                val tipKeys = requireNotNull(hit.physicalBranchAccessKeys(index))
                assertFalse(tipKeys.any { it.rawSessionId() == "root" })
                assertTrue(tipKeys.any { it.rawSessionId() == "tip" })
                assertTrue(tipKeys.any { it.rawSessionId() == "older" })

                // Denying confirmed fork parent keeps independent tip readable.
                sprint.markPhysicalSessionDenied(root)
                val canOpenAfterParentDeny = access.captureDirectoryPermission(owner, tipKeys)
                assertTrue(hit.canReadPhysicalHit(index) { !sprint.isPhysicalSessionDenied("alpha", it) })
                assertTrue(canOpenAfterParentDeny())

                // Denying an unresolved alias blocks both physical hit read and captured permission.
                sprint.markPhysicalSessionDenied(older)
                assertFalse(hit.canReadPhysicalHit(index) { !sprint.isPhysicalSessionDenied("alpha", it) })
                assertFalse(canOpenAfterParentDeny())

                // Denying tip itself permanently invalidates captured permission even after re-grant.
                sprint.confirmPhysicalSessionAvailable(older)
                val beforeTipDeny = access.captureDirectoryPermission(owner, tipKeys)
                assertTrue(beforeTipDeny())
                sprint.markPhysicalSessionDenied(tip)
                assertFalse(beforeTipDeny())
                sprint.confirmPhysicalSessionAvailable(tip)
                assertFalse(beforeTipDeny())
            } finally {
                api.deactivate()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun messageSearchSeparatesConfirmedForksWithoutRelaxingChecksOnServerSnippets() {
        val root = profileSessionKey("alpha", "root")
        val tip = profileSessionKey("alpha", "tip")
        val raw = DirectorySession(root, setOf(root, tip), "shared", 10L, false)
        val link = SessionForkLink(root, tip, "Parent", "Branch")
        val lookup =
            object : SessionLookup {
                override val participants = setOf("alpha")
                override var searchIndex = SessionIdentityIndex.from(SessionDirectory(), forkLinks = listOf(link))

                override fun canRead(hit: LocalSessionSearchHit) = true

                override fun canRead(hit: RemoteSessionSearchHit) = true

                override suspend fun search(
                    query: String,
                    profile: String?,
                    external: Boolean,
                    manual: Boolean,
                ) = Result.success(RemoteSessionResults(emptyList()))
            }
        val parent = LocalSessionSearchHit(raw, null, null)
        val child = LocalSessionSearchHit(raw.copy(storedSessionId = tip), null, null)
        val cloud = RemoteSessionSearchHit("tip", "root", "alpha", "shared", "snippet", "cli")
        val opened = mutableListOf<String>()
        val denied = mutableSetOf<String>()

        fun rows(
            local: List<LocalSessionSearchHit>,
            remote: List<RemoteSessionSearchHit>,
        ) = buildMessageSearchSections(
            term = "shared",
            roster = listOf("alpha"),
            accessible = listOf("alpha"),
            verified = listOf("alpha"),
            botLabels = emptyMap(),
            rows = emptyList(),
            cached = local,
            matches = remote,
            artifacts = emptyList(),
            jobs = emptyList(),
            search = lookup,
            denied = { _, id -> id != null && id in denied },
            onConversation = {},
            onLocal = { opened += it.entry.storedSessionId },
            onRemote = { opened += it.sessionId },
            onBot = {},
            onAttachment = {},
            onScheduled = { _, _ -> },
        )["会话"].orEmpty()
        val local = listOf(parent, child)
        val remote = listOf(cloud.copy(sessionId = "root"), cloud)
        for (pair in listOf(local, local.reversed())) {
            val matches = rows(pair, emptyList())
            assertEquals(2, matches.size)
            matches.forEach { it.open() }
            assertEquals(pair.map { it.entry.storedSessionId }, opened)
            opened.clear()
        }
        assertEquals(2, rows(listOf(parent), listOf(cloud)).size)
        assertEquals(2, rows(emptyList(), remote).size)
        denied += "root"
        val allowed = rows(local, remote).single()
        allowed.open()
        assertEquals(listOf(tip), opened)
        assertTrue(rows(emptyList(), remote).isEmpty())
        denied += "tip"
        allowed.open()
        assertEquals(listOf(tip), opened)
        assertTrue(rows(local, remote).isEmpty())
        denied.clear()
        lookup.searchIndex = SessionIdentityIndex.from(SessionDirectory())
        assertEquals(1, rows(local, emptyList()).size)
        assertEquals(1, rows(emptyList(), remote).size)
    }

    @Test
    fun sidebarSearchUsesTheSameBotQualifiedRootForLocalAndCloudResults() {
        val root = profileSessionKey("alpha", "root")
        val tip = profileSessionKey("alpha", "tip")
        val local = DirectorySession(tip, setOf(tip), "shared", 10L, false, lineageRootId = "root", source = "cli")
        val body = LocalSessionSearchHit(local, "line 9", 9L)
        val cloud = RemoteSessionSearchHit("tip", "root", "alpha", "shared", "snippet", "cli")
        val opened = mutableListOf<String>()
        val merged =
            mergeSidebarSearchResults(
                emptyList(),
                listOf(body),
                listOf(cloud, cloud.copy(profile = "beta")),
                listOf("shared"),
                onLocalHit = { opened += it.entry.storedSessionId },
                onRemoteHit = { opened += it.profile },
            )
        assertEquals(2, merged.size)
        merged.single { !it.fromCloud }.item.onSelect()
        merged.single { it.fromCloud }.item.onSelect()
        assertEquals(listOf(tip, "beta"), opened)

        val child = LocalSessionSearchHit(local.copy(sessionId = root, storedSessionId = root, aliases = setOf(root)), null, null)
        val staleRoot = body.copy(entry = local.copy(lineageRootId = root))
        for (hits in listOf(listOf(staleRoot, child), listOf(child, staleRoot))) {
            val separate =
                mergeSidebarSearchResults(
                    emptyList(),
                    hits,
                    emptyList(),
                    listOf("shared"),
                    forkChildKeys = setOf(root),
                )
            assertEquals(2, separate.size)
            assertEquals(setOf("session:$root", "session:$tip"), separate.map { it.item.key }.toSet())
        }
    }

    @Test
    fun branchAccessKeysKeepUnprovenSessionIdAndLineageRootInReview() {
        val older = profileSessionKey("alpha", "older")
        val parent = profileSessionKey("alpha", "parent")
        val tip = profileSessionKey("alpha", "tip")
        val unproven =
            DirectorySession(
                sessionId = older,
                aliases = setOf(older, tip),
                title = "Fork",
                startedAt = 10L,
                running = false,
                storedSessionId = tip,
                lineageRootId = older,
                forkAfterRowId = 9L,
                branchedFrom = null,
            )
        val keys1 = unproven.branchAccessKeys(unproven.normalizedForForks(setOf(tip)), setOf(tip))
        assertTrue("Unproven sessionId/lineageRoot must stay in review: $keys1", older in keys1)
        val withParent = unproven.copy(branchedFrom = "parent", aliases = setOf(older, parent, tip))
        val parents = mapOf(tip to setOf(parent))
        val keys2 = withParent.branchAccessKeys(withParent.normalizedForForks(setOf(tip), parents), setOf(tip), parents)
        assertTrue("Unproven sessionId must stay in review even with branchedFrom: $keys2", older in keys2)
        assertFalse("Verified parent may be excluded from child review: $keys2", parent in keys2)
        val deniedRoot = profileSessionKey("alpha", "denied")
        val staleRow =
            DirectorySession(
                sessionId = profileSessionKey("alpha", "a"),
                aliases = setOf(profileSessionKey("alpha", "a"), tip),
                title = "Stale",
                startedAt = 10L,
                running = false,
                storedSessionId = tip,
                lineageRootId = deniedRoot,
                forkAfterRowId = null,
                branchedFrom = null,
            )
        val keys3 = staleRow.branchAccessKeys(staleRow.normalizedForForks(setOf(tip)), setOf(tip))
        assertTrue("Stale unproven lineageRootId must stay in review: $keys3", deniedRoot in keys3)
    }

    @Test
    fun unnormalizedForkRowCannotPoisonChildrenOrBindLocalForkHitToParent() {
        val root = profileSessionKey("alpha", "root")
        val tip = profileSessionKey("alpha", "tip")
        val parentEntry = DirectorySession(root, setOf(root, tip), "Parent", 10L, false, storedSessionId = root, source = "cli")
        val childEntry = DirectorySession(root, setOf(root, tip), "Branch", 20L, false, storedSessionId = tip, source = "cli")
        val unnormalizedFork =
            SessionSidebarItem(
                key = "session:$tip",
                title = "Branch",
                status = null,
                selected = false,
                lastActiveAt = 20L,
                onSelect = {},
                directoryEntry = childEntry,
                sessionIds = setOf(root, tip),
                isFork = true,
                profileName = "alpha",
                sourceChannel = "cli",
            )
        val parentRow =
            SessionSidebarItem(
                key = "session:$root",
                title = "Parent",
                status = null,
                selected = false,
                lastActiveAt = 10L,
                onSelect = {},
                directoryEntry = parentEntry,
                sessionIds = setOf(root),
                isFork = false,
                profileName = "alpha",
                sourceChannel = "cli",
            )
        for (order in listOf(listOf(parentRow, unnormalizedFork), listOf(unnormalizedFork, parentRow))) {
            val merged =
                mergeSidebarSearchResults(
                    visible = order,
                    localHits = listOf(LocalSessionSearchHit(parentEntry, "parent hit", 1L)),
                    remoteHits = emptyList(),
                    terms = listOf("parent"),
                ).single()
            assertFalse("Parent hit must not be reclassified as fork", merged.item.isFork)
            assertEquals("session:$root", merged.item.key)

            val remoteMerged =
                mergeSidebarSearchResults(
                    visible = order,
                    localHits = emptyList(),
                    remoteHits = listOf(RemoteSessionSearchHit("root", "root", "alpha", "Parent", "snippet", "cli")),
                    terms = listOf("parent"),
                ).single()
            assertFalse("Remote parent hit must not be reclassified as fork", remoteMerged.item.isFork)
            assertEquals("session:$root", remoteMerged.item.key)
        }

        // Link-only local fork hit must not bind to visible parent row or leak parent id into sessionIds.
        val linkOnlyMerge =
            mergeSidebarSearchResults(
                visible = listOf(parentRow),
                localHits = listOf(LocalSessionSearchHit(childEntry, "branch hit", 2L)),
                remoteHits = emptyList(),
                terms = listOf("branch"),
                forkChildKeys = setOf(tip),
            ).single()
        assertEquals("session:$tip", linkOnlyMerge.item.key)
        assertTrue(linkOnlyMerge.item.isFork)
        assertEquals(setOf(tip), linkOnlyMerge.item.sessionIds)

        // Merged forkParentsByChild must exclude verified parent even when forkIndex lacks it.
        val verifiedMerged =
            mergeSidebarSearchResults(
                visible = listOf(parentRow),
                localHits = listOf(LocalSessionSearchHit(childEntry, "branch hit", 2L)),
                remoteHits = emptyList(),
                terms = listOf("branch"),
                forkChildKeys = setOf(tip),
                forkParentsByChild = mapOf(tip to setOf(root)),
            ).single()
        assertFalse("Verified parent must not stay in child reviewAliases", root in verifiedMerged.item.reviewAliases)

        // Unflagged fork row placed before parent must not hijack non-fork parent hits (local or remote).
        val unflaggedOrder = listOf(unnormalizedFork.copy(isFork = false), parentRow)
        val localUnflagged =
            mergeSidebarSearchResults(
                visible = unflaggedOrder,
                localHits = listOf(LocalSessionSearchHit(parentEntry, "parent hit", 1L)),
                remoteHits = emptyList(),
                terms = listOf("parent"),
                forkChildKeys = setOf(tip),
            ).single()
        assertFalse(localUnflagged.item.isFork)
        assertEquals("session:$root", localUnflagged.item.key)
        val remoteUnflagged =
            mergeSidebarSearchResults(
                visible = unflaggedOrder,
                localHits = emptyList(),
                remoteHits = listOf(RemoteSessionSearchHit("root", "root", "alpha", "Parent", "snippet", "cli")),
                terms = listOf("parent"),
                forkChildKeys = setOf(tip),
            ).single()
        assertFalse(remoteUnflagged.item.isFork)
        assertEquals("session:$root", remoteUnflagged.item.key)

        // Unflagged directory-level fork adds storedSessionId to children and synthesized fork strips unproven sessionId.
        val older = profileSessionKey("alpha", "older")
        val dirFork =
            DirectorySession(
                sessionId = older,
                aliases = setOf(older, root, tip),
                title = "DirFork",
                startedAt = 25L,
                running = false,
                storedSessionId = tip,
                branchedFrom = "root",
                source = "cli",
            )
        val unflaggedDirRow =
            SessionSidebarItem(
                key = "session:$tip",
                title = "DirFork",
                status = null,
                selected = false,
                lastActiveAt = 25L,
                onSelect = {},
                directoryEntry = dirFork,
                sessionIds = setOf(root, tip),
                isFork = false,
                profileName = "alpha",
                sourceChannel = "cli",
            )
        val dirRemote =
            mergeSidebarSearchResults(
                visible = listOf(unflaggedDirRow, parentRow),
                localHits = emptyList(),
                remoteHits = listOf(RemoteSessionSearchHit("tip", "root", "alpha", "DirFork", "snippet", "cli")),
                terms = listOf("dirfork"),
            ).single()
        assertEquals("session:$tip", dirRemote.item.key)
        assertTrue(dirRemote.item.isFork)
        assertEquals(setOf(tip), dirRemote.item.sessionIds)
        assertTrue(older in dirRemote.item.accessReviewKeys())
        assertFalse(root in dirRemote.item.accessReviewKeys())
        val parentOnUnflaggedDir =
            mergeSidebarSearchResults(
                visible = listOf(unflaggedDirRow, parentRow),
                localHits = listOf(LocalSessionSearchHit(parentEntry, "parent hit", 4L)),
                remoteHits = emptyList(),
                terms = listOf("parent"),
            ).single()
        assertFalse(parentOnUnflaggedDir.item.isFork)
        assertEquals("session:$root", parentOnUnflaggedDir.item.key)
        val synthFork =
            mergeSidebarSearchResults(
                visible = emptyList(),
                localHits = listOf(LocalSessionSearchHit(dirFork, "hit", 3L)),
                remoteHits = emptyList(),
                terms = listOf("dirfork"),
                forkChildKeys = setOf(tip),
                forkParentsByChild = mapOf(tip to setOf(root)),
            ).single()
        assertEquals(setOf(tip), synthFork.item.sessionIds)
        assertTrue("Unproven sessionId must stay in reviewAliases", older in synthFork.item.reviewAliases)

        // Known fork row without directoryEntry retains unproven aliases across both local and remote hits.
        val knownNoDirExtra =
            SessionSidebarItem(
                key = "session:$tip",
                title = "ForkNoDir",
                status = null,
                selected = false,
                lastActiveAt = 30L,
                onSelect = {},
                directoryEntry = null,
                localHistoryKey = tip,
                sessionIds = setOf(tip, older),
                isFork = true,
                profileName = "alpha",
                sourceChannel = "cli",
            )
        val minimalTip =
            DirectorySession(
                sessionId = tip,
                aliases = setOf(tip),
                title = "ForkNoDir",
                startedAt = 30L,
                running = false,
                storedSessionId = tip,
                source = "cli",
            )
        val localNoDir =
            mergeSidebarSearchResults(
                visible = listOf(knownNoDirExtra),
                localHits = listOf(LocalSessionSearchHit(minimalTip, "tip hit", 5L)),
                remoteHits = emptyList(),
                terms = listOf("tip"),
                forkChildKeys = setOf(tip),
            ).single()
        assertEquals(setOf(tip), localNoDir.item.sessionIds)
        assertTrue(older in localNoDir.item.accessReviewKeys())
        val remoteNoDir =
            mergeSidebarSearchResults(
                visible = listOf(knownNoDirExtra),
                localHits = emptyList(),
                remoteHits = listOf(RemoteSessionSearchHit("tip", "root", "alpha", "ForkNoDir", "snippet", "cli")),
                terms = listOf("tip"),
                forkChildKeys = setOf(tip),
                forkParentsByChild = mapOf(tip to setOf(root)),
            ).single()
        assertEquals(setOf(tip), remoteNoDir.item.sessionIds)
        assertTrue(older in remoteNoDir.item.accessReviewKeys())
        assertFalse(root in remoteNoDir.item.accessReviewKeys())

        // Known fork row without directoryEntry adopts unproven older alias from local hit while excluding parent.
        val knownNoDirMinimal = knownNoDirExtra.copy(sessionIds = setOf(tip))
        val localNoDirFromDirFork =
            mergeSidebarSearchResults(
                visible = listOf(knownNoDirMinimal),
                localHits = listOf(LocalSessionSearchHit(dirFork, "dir hit", 6L)),
                remoteHits = emptyList(),
                terms = listOf("dir"),
                forkChildKeys = setOf(tip),
                forkParentsByChild = mapOf(tip to setOf(root)),
            ).single()
        assertEquals(setOf(tip), localNoDirFromDirFork.item.sessionIds)
        assertTrue(older in localNoDirFromDirFork.item.accessReviewKeys())
        assertFalse(root in localNoDirFromDirFork.item.accessReviewKeys())

        // Alias-only forkChildKeys promotes unflagged row to fork and keeps own sessionId while dropping parent.
        val childAlias = profileSessionKey("alpha", "child-alias")
        val aliasOnlyEntry =
            DirectorySession(
                sessionId = childAlias,
                aliases = setOf(childAlias, root, tip),
                title = "AliasFork",
                startedAt = 35L,
                running = false,
                storedSessionId = tip,
                source = "cli",
            )
        val aliasOnlyRow =
            SessionSidebarItem(
                key = "session:$tip",
                title = "AliasFork",
                status = null,
                selected = false,
                lastActiveAt = 35L,
                onSelect = {},
                directoryEntry = aliasOnlyEntry,
                sessionIds = setOf(childAlias, root, tip),
                isFork = false,
                profileName = "alpha",
                sourceChannel = "cli",
            )
        val aliasOnlyRemote =
            mergeSidebarSearchResults(
                visible = listOf(aliasOnlyRow),
                localHits = emptyList(),
                remoteHits = listOf(RemoteSessionSearchHit("tip", "root", "alpha", "AliasFork", "snippet", "cli")),
                terms = listOf("alias"),
                forkChildKeys = setOf(childAlias),
                forkParentsByChild = mapOf(tip to setOf(root)),
            ).single()
        assertTrue(aliasOnlyRemote.item.isFork)
        assertEquals(setOf(tip), aliasOnlyRemote.item.sessionIds)
        assertTrue(childAlias in aliasOnlyRemote.item.accessReviewKeys())
        assertFalse(root in aliasOnlyRemote.item.accessReviewKeys())

        // Synthesized remote fork isolates lineageRootId/aliases and routes root by verification state.
        val synthRemoteUnverified =
            mergeSidebarSearchResults(
                visible = emptyList(),
                localHits = emptyList(),
                remoteHits = listOf(RemoteSessionSearchHit("tip", "root", "alpha", "SynthFork", "snippet", "cli")),
                terms = listOf("synth"),
                forkChildKeys = setOf(tip),
            ).single()
        assertEquals(tip, synthRemoteUnverified.item.directoryEntry?.lineageRootId)
        assertEquals(setOf(tip), synthRemoteUnverified.item.directoryEntry?.aliases)
        assertEquals(setOf(tip), synthRemoteUnverified.item.sessionIds)
        assertTrue(root in synthRemoteUnverified.item.accessReviewKeys())
        val synthRemoteVerified =
            mergeSidebarSearchResults(
                visible = emptyList(),
                localHits = emptyList(),
                remoteHits = listOf(RemoteSessionSearchHit("tip", "root", "alpha", "SynthFork", "snippet", "cli")),
                terms = listOf("synth"),
                forkChildKeys = setOf(tip),
                forkParentsByChild = mapOf(tip to setOf(root)),
            ).single()
        assertEquals(tip, synthRemoteVerified.item.directoryEntry?.lineageRootId)
        assertEquals(setOf(tip), synthRemoteVerified.item.directoryEntry?.aliases)
        assertEquals(setOf(tip), synthRemoteVerified.item.sessionIds)
        assertFalse(root in synthRemoteVerified.item.accessReviewKeys())
        assertTrue(root in synthRemoteVerified.item.deletionAliases)
    }

    @Test
    fun limitsByCodePointAndRejectsUnqualifiedSessionsOrWrongOwner() =
        runBlocking {
            assertTrue("😀".repeat(200).fitsRemoteSessionSearch())
            assertFalse("😀".repeat(201).fitsRemoteSessionSearch())
            withDashboardTestApi { server, api ->
                val client = api.sessionControl("local", GatewayCapabilityCache(), SessionWriteCoordinator())

                fun row(
                    profile: String?,
                    id: String,
                    source: String,
                ) = JSONObject()
                    .put("profile", profile)
                    .put("session_id", id)
                    .put("source", source)
                    .put("title", "Test")
                val rows =
                    JSONArray()
                        .put(row("beta", "same", "cli"))
                        .put(row("alpha", "same", "cli").put("archived", 1).put("lineage_root", "root"))
                        .put(row("alpha", "file/other", "cli"))
                        .put(row("alpha", "third", "telegram"))
                        .put(row("alpha", "s4", "cli").put("id", "another"))
                        .put(row(null, "missing", "cli"))

                fun enqueue() {
                    server.enqueue(
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(JSONObject().put("results", rows).toString()),
                    )
                }
                enqueue()
                val hit = client.searchSessions("alpha", "Test").single()
                assertEquals("same", hit.sessionId)
                assertEquals("root", hit.lineageRootId)
                assertTrue(hit.archived)
                assertEquals("alpha", server.takeRequest().requestUrl?.queryParameter("profile"))
                enqueue()
                val all = client.searchSessions("alpha", "Test", includeExternalSources = true)
                assertEquals(listOf("same", "third"), all.map { it.sessionId })
                try {
                    client.searchSessions("alpha", "Test", guard = { throw CancellationException("changed") })
                    fail("sent query after switching")
                } catch (_: CancellationException) {
                    assertEquals(2, server.requestCount)
                }
            }
        }

    @Test
    fun sidebarSearchShowsCachedArchiveStatusAndKeepsTheOriginalHitForNavigation() {
        val key = profileSessionKey("alpha", "same")
        val entry = DirectorySession(key, setOf(key), "alpha", 100L, false, archived = true)
        val selected = mutableListOf<LocalSessionSearchHit>()
        for (message in listOf(null, 9L)) {
            val local = LocalSessionSearchHit(entry, if (message == null) null else "line 9", message)
            val row =
                mergeSidebarSearchResults(
                    emptyList(),
                    listOf(local),
                    emptyList(),
                    listOf("alpha"),
                    onLocalHit = { selected += it },
                ).single()
            assertFalse(row.fromCloud)
            assertTrue(row.archived)
            assertEquals(local.snippet, row.snippet)
            assertTrue(selected.isEmpty())
            row.item.onSelect()
            assertTrue(local === selected.single())
            selected.clear()
        }
    }

    @Test
    fun archiveLabelsStayWithOnePhysicalSessionWhenTheLocalMessageReplacesTheCloudSummary() {
        val key = profileSessionKey("alpha", "same")
        val root = profileSessionKey("alpha", "root")
        val entry = DirectorySession(key, setOf(key), "alpha", 100L, false, lineageRootId = root)
        val hit = LocalSessionSearchHit(entry, "line 9", 9L)
        val remote = RemoteSessionSearchHit("same", "root", "alpha", "alpha", "text", "cli", archived = true)
        val selected = mutableListOf<LocalSessionSearchHit>()

        fun rows(vararg cloud: RemoteSessionSearchHit) =
            mergeSidebarSearchResults(
                emptyList(),
                listOf(hit),
                cloud.toList(),
                listOf("alpha"),
                onLocalHit = { selected += it },
                onRemoteHit = { error("Local position must win") },
            )

        val both = rows(remote, remote.copy(profile = "beta", archived = false))
        assertEquals(2, both.size)
        assertFalse(both.single { it.fromCloud }.archived)
        val local = both.single { !it.fromCloud }
        assertTrue(local.archived)
        assertEquals("line 9", local.snippet)
        assertTrue(selected.isEmpty())
        local.item.onSelect()
        assertTrue(hit === selected.single())
        assertFalse(hit.entry.archived)
        assertFalse(rows(remote.copy(sessionId = "other")).single().archived)
        assertFalse(rows(remote.copy(source = "telegram")).single().archived)
        assertFalse(rows(remote.copy(profile = "beta")).single { !it.fromCloud }.archived)
        assertFalse(rows(remote.copy(archived = false)).single().archived)
    }

    @Test
    fun currentDirectoryArchiveLabelsReplaceAStaleCachedFlagOnlyForTheSamePhysicalSession() {
        val tip = profileSessionKey("alpha", "tip")
        val earlier = profileSessionKey("alpha", "earlier")
        val entry = DirectorySession(tip, setOf(tip, earlier), "same", 100L, false)
        val current =
            SessionSidebarItem(
                key = "same",
                title = entry.title,
                status = null,
                selected = false,
                lastActiveAt = 100L,
                onSelect = { error("No navigation while matching") },
                directoryEntry = entry,
                sessionIds = entry.aliases,
            )

        fun label(
            row: SessionSidebarItem,
            cached: DirectorySession,
        ) = mergeSidebarSearchResults(
            listOf(row),
            listOf(LocalSessionSearchHit(cached, "line", 9L)),
            emptyList(),
            listOf("line"),
        ).single().archived

        val archived = current.copy(cloudArchived = true)
        assertFalse(label(current, entry.copy(archived = true)))
        assertTrue(label(archived, entry))
        assertFalse(label(archived, entry.copy(storedSessionId = earlier)))
        assertTrue(label(current, entry.copy(storedSessionId = earlier, archived = true)))
    }

    @Test
    fun drawerUsesExactLocalPositionAheadOfServerSnippetAndNeverMergesTwoBots() {
        val scoped = profileSessionKey("alpha", "same")
        val local =
            LocalSessionSearchHit(
                DirectorySession(scoped, setOf(scoped), "alpha", 100L, false),
                "line 9",
                9,
            )
        val hits = listOf("alpha", "beta").map { RemoteSessionSearchHit("same", "same", it, it, "title", "cli") }
        var opened = ""
        val result =
            mergeSidebarSearchResults(
                emptyList(),
                listOf(local),
                hits,
                listOf("title"),
                onLocalHit = { opened = "local ${it.messageId}" },
                onRemoteHit = { opened = it.profile },
            )
        assertEquals(2, result.size)
        result.single { !it.fromCloud }.item.onSelect()
        assertEquals("local 9", opened)
        result.single { it.fromCloud }.item.onSelect()
        assertEquals("beta", opened)
    }

    @Test
    fun titleMatchStillReturnsAllFourBodyHitsIncludingDuplicateTextsAndMultiPhysicalHistories() =
        runBlocking {
            val db = FakeSessionSearchDb()
            val p1 =
                DirectorySession(
                    sessionId = "alpha/s1",
                    aliases = setOf("alpha/s1"),
                    title = "项目计划 旧分支",
                    startedAt = 100L,
                    running = false,
                    lastActiveAt = 100L,
                    storedSessionId = "alpha/p1",
                    lineageRootId = "alpha/root",
                    source = "cli",
                )
            val p2 =
                DirectorySession(
                    sessionId = "alpha/s2",
                    aliases = setOf("alpha/s2"),
                    title = "项目计划 主分支",
                    startedAt = 200L,
                    running = false,
                    lastActiveAt = 200L,
                    storedSessionId = "alpha/p2",
                    lineageRootId = "alpha/root",
                    source = "cli",
                )
            db.addSession(p1)
            db.addSession(p2)
            db.addBody("alpha/p1", "server:1", 1L, "user", 110L, "重复正文 计划核对")
            db.addBody("alpha/p1", "server:2", 2L, "assistant", 120L, "重复正文 计划核对")
            db.addBody("alpha/p2", "server:3", 3L, "user", 210L, "第三条 计划确认")
            db.addBody("alpha/p2", "server:4", 4L, "assistant", 220L, "第四条 计划落地")

            val search = LocalSessionSearch.forTestingDatabase(db, owner = "acct-1")
            val hits = search.search("计划")
            val sessionHits = hits.filterNot(LocalSessionSearchHit::isMessageHit)
            val messageHits = hits.filter(LocalSessionSearchHit::isMessageHit)

            assertEquals(2, sessionHits.size)
            assertEquals(4, messageHits.size)
            assertEquals(listOf(4L, 3L, 2L, 1L), messageHits.map { it.messageId })
            assertEquals(listOf("alpha/p2", "alpha/p2", "alpha/p1", "alpha/p1"), messageHits.map { it.entry.storedSessionId })
            assertEquals(4, messageHits.map(LocalSessionSearchHit::stableKey).distinct().size)
            assertEquals("assistant", messageHits.first().role)
            assertEquals("user", messageHits[1].role)
            assertEquals(4L, search.cachedMessage(messageHits.first())?.serverId)
            assertEquals("重复正文 计划核对", search.cachedMessage(messageHits[2])?.plainText)
            assertEquals("重复正文 计划核对", search.cachedMessage(messageHits[3])?.plainText)

            // Older branch title-only match must remain discoverable even when the newest tip lacks the term.
            val oldTitleHits = search.search("旧分支")
            assertEquals(listOf("alpha/p1"), oldTitleHits.map { it.entry.storedSessionId })
            assertNull(oldTitleHits.single().snippet)
        }

    @Test
    fun isolatesBotsWithSameBareLineageAndLocalOnlyMessages() =
        runBlocking {
            val db = FakeSessionSearchDb()
            val alphaKey = profileSessionKey("alpha", "s1")
            val betaKey = profileSessionKey("beta", "s1")
            db.addSession(
                DirectorySession(
                    sessionId = alphaKey,
                    aliases = setOf(alphaKey),
                    title = "共同标题",
                    startedAt = 100L,
                    running = false,
                    lastActiveAt = 100L,
                    storedSessionId = alphaKey,
                    lineageRootId = "shared-root",
                    source = "cli",
                ),
            )
            db.addSession(
                DirectorySession(
                    sessionId = betaKey,
                    aliases = setOf(betaKey),
                    title = "共同标题",
                    startedAt = 120L,
                    running = false,
                    lastActiveAt = 120L,
                    storedSessionId = betaKey,
                    lineageRootId = "shared-root",
                    source = "cli",
                ),
            )
            db.addBody(alphaKey, "local:user:a", null, "user", 101L, "同文 核查")
            db.addBody(alphaKey, "local:user:b", null, "user", 102L, "同文 核查")
            db.addBody(betaKey, "server:1", 1L, "assistant", 121L, "同文 核查")

            val search = LocalSessionSearch.forTestingDatabase(db, owner = "acct-1")
            val hits = search.search("核查")
            val messages = hits.filter(LocalSessionSearchHit::isMessageHit)
            assertEquals(3, messages.size)
            assertEquals(3, messages.map(LocalSessionSearchHit::stableKey).distinct().size)

            val lookup =
                object : SessionLookup {
                    override val participants = setOf("alpha", "beta")

                    override fun canRead(hit: LocalSessionSearchHit) = true

                    override fun canRead(hit: RemoteSessionSearchHit) = true

                    override suspend fun search(
                        query: String,
                        profile: String?,
                        external: Boolean,
                        manual: Boolean,
                    ) = Result.success(RemoteSessionResults(emptyList()))
                }
            val sections =
                buildMessageSearchSections(
                    term = "核查",
                    roster = listOf("alpha", "beta"),
                    accessible = listOf("alpha", "beta"),
                    verified = listOf("alpha", "beta"),
                    botLabels = mapOf("alpha" to "助手", "beta" to "助手"),
                    rows = emptyList(),
                    cached = hits,
                    matches = emptyList(),
                    artifacts = emptyList(),
                    jobs = emptyList(),
                    search = lookup,
                    denied = { _, _ -> false },
                    onConversation = {},
                    onLocal = {},
                    onRemote = {},
                    onBot = {},
                    onAttachment = {},
                    onScheduled = { _, _ -> },
                )
            val messageRows = sections["消息"].orEmpty()
            assertEquals(3, messageRows.size)
            assertTrue(messageRows.any { "助手 (alpha)" in it.summary && "仅本机" in it.summary })
            assertTrue(messageRows.any { "助手 (beta)" in it.summary })

            // Verify sidebar merge keeps exact local message hit even when a title hit appears first.
            val scoped = alphaKey
            val titleHit =
                LocalSessionSearchHit(
                    DirectorySession(
                        scoped,
                        setOf(scoped),
                        "title",
                        100L,
                        false,
                        storedSessionId = scoped,
                        lineageRootId = "shared-root",
                        source = "cli",
                    ),
                    null,
                    null,
                )
            val bodyHit =
                LocalSessionSearchHit(
                    DirectorySession(
                        scoped,
                        setOf(scoped),
                        "title",
                        100L,
                        false,
                        storedSessionId = scoped,
                        lineageRootId = "shared-root",
                        source = "cli",
                    ),
                    "line 9",
                    9L,
                )
            var picked = ""
            val merged =
                mergeSidebarSearchResults(
                    emptyList(),
                    listOf(titleHit, bodyHit),
                    listOf(RemoteSessionSearchHit("s1", "shared-root", "beta", "title", snippet = "title", source = "cli")),
                    listOf("title"),
                    onLocalHit = { picked = "local ${it.messageId}" },
                    onRemoteHit = { picked = it.profile },
                )
            assertEquals(2, merged.size)
            merged.single { !it.fromCloud }.item.onSelect()
            assertEquals("local 9", picked)
            merged.single { it.fromCloud }.item.onSelect()
            assertEquals("beta", picked)
        }

    @Test
    fun handlesLongTextWindowNfkcExpansionSurrogatePairsAndStaleGuard() =
        runBlocking {
            val longPrefix = "ﬁ😀".repeat(800)
            val longText = "${longPrefix}核心关键词位于尾部结束。"
            val snippet = sessionSearchSnippet(longText, "核心关键词")
            assertTrue(snippet.startsWith("…"))
            assertTrue(snippet.contains("核心关键词"))

            val longTerm = "长".repeat(120)
            val longTermSnippet = sessionSearchSnippet("前".repeat(100) + longTerm + "后".repeat(100), longTerm)
            assertTrue(longTermSnippet.contains(longTerm))

            val ranges = findFoldedTermRanges("😀 ＡＢＣ ﬁle İstanbul", listOf("abc", "file", "i\u0307stanbul"))
            assertNotNull(ranges)
            assertEquals(3, ranges.size)
            for (range in ranges) {
                assertTrue(range.first >= 0 && range.last < "😀 ＡＢＣ ﬁle İstanbul".length)
            }

            val db = FakeSessionSearchDb()
            db.addSession(
                DirectorySession(
                    sessionId = "alpha/long",
                    aliases = setOf("alpha/long"),
                    title = "长文窗口",
                    startedAt = 10L,
                    running = false,
                    lastActiveAt = 10L,
                    storedSessionId = "alpha/long",
                    lineageRootId = "alpha/long",
                    source = "cli",
                ),
            )
            db.addBody("alpha/long", "server:7", 7L, "assistant", 20L, "ﬁ".repeat(600) + "尾部命中标记" + "尾".repeat(17_000))
            val search = LocalSessionSearch.forTestingDatabase(db, owner = "acct-long")
            val hit = search.search("尾部命中标记").single(LocalSessionSearchHit::isMessageHit)
            assertTrue(hit.snippet.orEmpty().contains("尾部命中标记"))
            assertEquals(7L, search.cachedMessage(hit)?.serverId)
            assertTrue(
                search
                    .cachedMessage(hit)
                    ?.plainText
                    .orEmpty()
                    .length > 17_000,
            )

            val guard = SidebarSearchRequestGuard()
            val oldToken = guard.begin("旧词", "0:0")
            val newToken = guard.begin("新词", "0:0")
            assertFalse(guard.isCurrent(oldToken, "旧词", "0:0"))
            assertTrue(guard.isCurrent(newToken, "新词", "0:0"))
            guard.invalidate()
            assertFalse(guard.isCurrent(newToken, "新词", "0:0"))
        }

    @Test
    fun remoteFallbackUsesTheSameBranchAsTheVisibleRowAndKeepsCompressedHistory() {
        val root = profileSessionKey("alpha", "old")
        val tip = profileSessionKey("alpha", "new")
        val foreign = profileSessionKey("beta", "new")
        val hit = RemoteSessionSearchHit("new", "old", "alpha", "Report", "found", "cli", lastActiveAt = 27L)
        val opened = mutableListOf<LocalSessionSearchHit>()
        val direct = mutableListOf<RemoteSessionSearchHit>()

        fun row(
            children: Set<String>,
            visible: List<SessionSidebarItem> = emptyList(),
            select: ((RemoteSessionSearchHit) -> Unit)? = null,
        ) = mergeSidebarSearchResults(
            visible = visible,
            localHits = emptyList(),
            remoteHits = listOf(hit),
            terms = listOf("report"),
            forkChildKeys = children,
            onRemoteFallback = { original, local ->
                assertTrue(original === hit)
                opened += local
            },
            onRemoteHit = select,
        ).single().item

        for (children in listOf(setOf(tip), setOf(root), setOf(foreign), emptySet())) {
            opened.clear()
            val item = row(children)
            assertTrue(opened.isEmpty())
            item.onSelect()
            val local = opened.single()
            val anchor = if (tip in children || root in children) tip else root
            assertEquals(tip, local.entry.storedSessionId)
            assertEquals(anchor, local.entry.lineageRootId)
            assertEquals(setOf(tip, anchor), local.entry.aliases)
            assertEquals(item.sessionIds, local.entry.aliases)
            assertEquals(anchor, item.directoryEntry?.lineageRootId)
            assertEquals(item.sessionIds, item.directoryEntry?.aliases)
            assertTrue(root in item.deletionReviewKeys())
            if (root in children) assertFalse(root in item.accessReviewKeys())
            assertEquals(hit.lastActiveAt, local.entry.lastActiveAt)
            assertEquals(hit.title, local.entry.title)
            assertEquals(hit.snippet, local.snippet)
            assertNull(local.messageId)
        }
        // A visible branch can establish the physical identity before either index has caught up.
        opened.clear()
        val branch = row(setOf(tip))
        val inferred = row(emptySet(), visible = listOf(branch))
        assertTrue(inferred.isFork)
        assertTrue(opened.isEmpty())
        inferred.onSelect()
        assertEquals(setOf(tip), opened.single().entry.aliases)
        assertEquals(tip, opened.single().entry.lineageRootId)

        opened.clear()
        row(setOf(tip)) { direct += it }.onSelect()
        assertEquals(listOf(hit), direct)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun nonForkKnownSearchMatchesStripConfirmedForkChildKeys() {
        val root = profileSessionKey("alpha", "root-main")
        val rootAlias = profileSessionKey("alpha", "root-alias")
        val childKey = profileSessionKey("alpha", "child-fork")
        val rootEntry =
            DirectorySession(
                sessionId = root,
                aliases = setOf(root, rootAlias),
                title = "Main Thread",
                startedAt = 10L,
                running = false,
                storedSessionId = root,
                source = "cli",
            )
        val known =
            SessionSidebarItem(
                key = "session:$root",
                title = "Main Thread",
                status = null,
                selected = false,
                lastActiveAt = 10L,
                onSelect = {},
                directoryEntry = rootEntry,
                sessionIds = setOf(root, rootAlias, childKey),
                isFork = false,
                profileName = "alpha",
                sourceChannel = "cli",
            )
        val remoteMerged =
            mergeSidebarSearchResults(
                visible = listOf(known),
                localHits = emptyList(),
                remoteHits = listOf(RemoteSessionSearchHit("root-main", "root-main", "alpha", "Main Thread", "hit", "cli")),
                terms = listOf("main"),
                forkChildKeys = setOf(childKey),
            ).single()
        assertFalse(remoteMerged.item.isFork)
        assertEquals(setOf(root, rootAlias), remoteMerged.item.sessionIds)

        val localMerged =
            mergeSidebarSearchResults(
                visible = listOf(known),
                localHits = listOf(LocalSessionSearchHit(rootEntry, "hit", 1L)),
                remoteHits = emptyList(),
                terms = listOf("main"),
                forkChildKeys = setOf(childKey),
            ).single()
        assertFalse(localMerged.item.isFork)
        assertEquals(setOf(root, rootAlias), localMerged.item.sessionIds)

        val review = profileSessionKey("alpha", "older-unresolved")
        var selected = 0
        val visible =
            known.copy(
                onSelect = { selected++ },
                reviewAliases = setOf(review),
                cloudArchived = true,
            )
        val titleOnly =
            mergeSidebarSearchResults(
                visible = listOf(visible),
                localHits = emptyList(),
                remoteHits = emptyList(),
                terms = listOf("main"),
                forkChildKeys = setOf(childKey),
            ).single()
        assertEquals(
            visible.copy(sessionIds = setOf(root, rootAlias), deletionAliases = setOf(childKey)),
            titleOnly.item,
        )
        assertTrue(titleOnly.archived)
        titleOnly.item.onSelect()
        assertEquals(1, selected)
        for (row in listOf(remoteMerged, localMerged, titleOnly)) {
            assertTrue(row.item.allowsSessionAccess("alpha") { _, id -> id == "child-fork" })
            assertTrue(childKey in row.item.deletionReviewKeys())
        }
        assertFalse(titleOnly.item.allowsSessionAccess("alpha") { _, id -> id == "older-unresolved" })

        val foreign = profileSessionKey("beta", "child-fork")
        val existing = profileSessionKey("alpha", "deletion-only")
        val mixed = visible.copy(sessionIds = visible.sessionIds + foreign, deletionAliases = setOf(existing))
        val remoteHit = RemoteSessionSearchHit("root-main", "root-main", "alpha", "Main Thread", "hit", "cli")
        val localHit = LocalSessionSearchHit(rootEntry, "hit", 1L)
        for (source in listOf("title", "local", "remote")) {
            val row =
                mergeSidebarSearchResults(
                    visible = listOf(mixed),
                    localHits = if (source == "local") listOf(localHit) else emptyList(),
                    remoteHits = if (source == "remote") listOf(remoteHit) else emptyList(),
                    terms = listOf("main"),
                    forkChildKeys = setOf(childKey, foreign),
                ).single().item
            assertEquals(source, setOf(root, rootAlias), row.sessionIds)
            assertEquals(source, setOf(review, foreign), row.reviewAliases)
            assertEquals(source, setOf(childKey, existing), row.deletionAliases)
            assertEquals(source, mixed.deletionReviewKeys(), row.deletionReviewKeys())
            assertFalse(source, row.allowsSessionAccess("alpha") { _, _ -> false })
        }

        val childA = profileSessionKey("alpha", "child-a")
        val childB = profileSessionKey("alpha", "child-b")
        val unanchored =
            SessionSidebarItem(
                key = "group:main",
                title = "Main Thread",
                status = null,
                selected = false,
                lastActiveAt = 0L,
                sessionIds = setOf(childA, childB),
                profileName = "alpha",
                onSelect = {},
            )
        val unanchoredHit =
            mergeSidebarSearchResults(
                visible = listOf(unanchored),
                localHits = emptyList(),
                remoteHits = emptyList(),
                terms = listOf("main"),
                forkChildKeys = setOf(childA, childB),
            ).single().item
        assertEquals(setOf(childA, childB), unanchoredHit.sessionIds)
        assertTrue(unanchoredHit.accessReviewKeys().containsAll(setOf(childA, childB)))
        assertFalse(unanchoredHit.allowsSessionAccess("alpha") { _, id -> id == "child-a" })
        assertFalse(unanchored.copy(sessionIds = emptySet()).allowsSessionAccess("alpha") { _, _ -> false })
    }
}

private class FakeSessionSearchDb : SessionSearchDb {
    private data class BodyRow(
        val storedId: String,
        val bodyKey: String,
        val serverId: Long?,
        val role: String,
        val sentAt: Long,
        val body: String,
        val folded: String,
    )

    private val sessions = linkedMapOf<String, DirectorySession>()
    private val bodies = mutableListOf<BodyRow>()

    fun addSession(entry: DirectorySession) {
        sessions[entry.storedSessionId] = entry
    }

    fun addBody(
        storedId: String,
        bodyKey: String,
        serverId: Long?,
        role: String,
        sentAt: Long,
        body: String,
    ) {
        bodies += BodyRow(storedId, bodyKey, serverId, role, sentAt, body, foldSessionSearchText(body))
    }

    override fun rawQuery(
        sql: String,
        selectionArgs: Array<String>?,
    ): SearchRowCursor {
        val normalized = sql.replace(Regex("\\s+"), " ").trim()
        return when {
            normalized.startsWith("SELECT $SEARCH_SESSION_COLUMNS FROM sessions") -> {
                val rows =
                    sessions.values
                        .sortedWith(
                            compareByDescending<DirectorySession> { it.lastActiveAt }
                                .thenByDescending { it.startedAt }
                                .thenByDescending { it.storedSessionId },
                        ).map { entry ->
                            listOf<Any?>(
                                entry.storedSessionId,
                                entry.sessionId,
                                entry.lineageRootId,
                                entry.title,
                                JSONArray(entry.aliases.sorted()).toString(),
                                entry.startedAt,
                                entry.lastActiveAt,
                                entry.messageCount,
                                1,
                                entry.source,
                                if (entry.archived) 1 else 0,
                                if (entry.pinned) 1 else 0,
                                entry.projectId,
                            )
                        }
                ListSearchRowCursor(rows)
            }
            normalized.startsWith("SELECT stored_id,body_key,server_id,instr(folded,?)") -> {
                val term = selectionArgs?.getOrNull(0).orEmpty()
                val marker = selectionArgs?.getOrNull(1).orEmpty()
                val rows =
                    bodies
                        .filter { cpInstr(it.folded, term) > 0 }
                        .sortedWith(
                            compareBy<BodyRow> { it.serverId == null }
                                .thenByDescending { it.sentAt }
                                .thenByDescending { it.serverId ?: Long.MIN_VALUE }
                                .thenBy { it.storedId }
                                .thenBy { it.bodyKey },
                        ).map { row ->
                            val markerPos = if (row.role == "user" && row.serverId != null) cpInstr(row.body, marker) else 0
                            listOf<Any?>(
                                row.storedId,
                                row.bodyKey,
                                row.serverId,
                                cpInstr(row.folded, term),
                                markerPos,
                                row.role,
                                row.sentAt,
                            )
                        }
                ListSearchRowCursor(rows)
            }
            normalized.startsWith("SELECT substr(body,?,") && normalized.contains(",length(body) FROM bodies") -> {
                val start = selectionArgs?.getOrNull(0)?.toIntOrNull() ?: 1
                val len =
                    Regex("substr\\(body,\\?,(\\d+)\\)")
                        .find(normalized)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull() ?: 192
                val storedId = selectionArgs?.getOrNull(1).orEmpty()
                val bodyKey = selectionArgs?.getOrNull(2).orEmpty()
                val row = bodies.firstOrNull { it.storedId == storedId && it.bodyKey == bodyKey }
                val rows =
                    if (row ==
                        null
                    ) {
                        emptyList()
                    } else {
                        listOf(listOf<Any?>(cpSubstr(row.body, start, len), row.body.codePointCount(0, row.body.length)))
                    }
                ListSearchRowCursor(rows)
            }
            normalized.startsWith("SELECT role,server_id,sent_at,length(body),substr(body,1,") -> {
                val len =
                    Regex("substr\\(body,1,(\\d+)\\)")
                        .find(normalized)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull() ?: 16_384
                val storedId = selectionArgs?.getOrNull(0).orEmpty()
                val bodyKey = selectionArgs?.getOrNull(1).orEmpty()
                val row = bodies.firstOrNull { it.storedId == storedId && it.bodyKey == bodyKey }
                val rows =
                    if (row == null) {
                        emptyList()
                    } else {
                        listOf(
                            listOf<Any?>(
                                row.role,
                                row.serverId,
                                row.sentAt,
                                row.body.codePointCount(0, row.body.length),
                                cpSubstr(row.body, 1, len),
                            ),
                        )
                    }
                ListSearchRowCursor(rows)
            }
            normalized.startsWith("SELECT substr(body,?,") -> {
                val start = selectionArgs?.getOrNull(0)?.toIntOrNull() ?: 1
                val len =
                    Regex("substr\\(body,\\?,(\\d+)\\)")
                        .find(normalized)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull() ?: 16_384
                val storedId = selectionArgs?.getOrNull(1).orEmpty()
                val bodyKey = selectionArgs?.getOrNull(2).orEmpty()
                val row = bodies.firstOrNull { it.storedId == storedId && it.bodyKey == bodyKey }
                val rows = if (row == null) emptyList() else listOf(listOf<Any?>(cpSubstr(row.body, start, len)))
                ListSearchRowCursor(rows)
            }
            else -> ListSearchRowCursor(emptyList())
        }
    }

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

    private fun cpInstr(
        haystack: String,
        needle: String,
    ): Int {
        if (needle.isEmpty()) return 1
        val idx = haystack.indexOf(needle)
        return if (idx < 0) 0 else haystack.codePointCount(0, idx) + 1
    }

    private fun cpSubstr(
        text: String,
        start1Based: Int,
        length: Int,
    ): String {
        val total = text.codePointCount(0, text.length)
        val fromCp = (start1Based - 1).coerceIn(0, total)
        val toCp = (fromCp + length).coerceIn(fromCp, total)
        return text.substring(text.offsetByCodePoints(0, fromCp), text.offsetByCodePoints(0, toCp))
    }
}

private class ListSearchRowCursor(
    private val rows: List<List<Any?>>,
) : SearchRowCursor {
    override var position: Int = -1
        private set
    override val columnCount: Int
        get() = rows.firstOrNull()?.size ?: 0

    override fun moveToFirst(): Boolean {
        position = 0
        return rows.isNotEmpty()
    }

    override fun moveToNext(): Boolean {
        position++
        return position in rows.indices
    }

    override fun isNull(columnIndex: Int): Boolean = rows[position][columnIndex] == null

    override fun getString(columnIndex: Int): String = rows[position][columnIndex]?.toString().orEmpty()

    override fun getInt(columnIndex: Int): Int = (rows[position][columnIndex] as? Number)?.toInt() ?: 0

    override fun getLong(columnIndex: Int): Long = (rows[position][columnIndex] as? Number)?.toLong() ?: 0L

    override fun close() = Unit
}
