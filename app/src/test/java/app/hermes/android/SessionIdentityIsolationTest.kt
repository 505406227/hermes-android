package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Expected ownership comes from the synthetic transcript, never from the index under test. */
class SessionIdentityIsolationTest {
    private fun key(
        raw: String,
        profile: String = "alpha",
    ) = profileSessionKey(profile, raw)

    private fun entry(
        id: String,
        root: String = id,
        profile: String = "alpha",
        aliases: Set<String> = emptySet(),
    ) = DirectorySession(
        sessionId = key(id, profile),
        aliases = (aliases + id + root).map { key(it, profile) }.toSet(),
        title = "Same title",
        startedAt = 10L,
        running = false,
        lineageRootId = key(root, profile),
        source = "desktop",
    )

    private fun local(
        id: String,
        profile: String = "alpha",
    ) = SessionState("$profile-$id").apply {
        botProfile = profile
        sessionId = id
    }

    private fun index(vararg rows: DirectorySession) = SessionIdentityIndex.from(SessionDirectory(stored = rows.toList()))

    @Test
    fun identicalForkPointsAndDeletionHintsDoNotJoinParentOrSiblingsInAnyOrder() {
        val parent = entry("parent", aliases = setOf("left", "right"))
        val left =
            entry("left", "parent").copy(
                branchedFrom = "parent",
                forkAfterRowId = 73L,
                deletionLineage = setOf(key("parent"), key("right"), key("delete-only")),
            )
        val right = entry("right", "parent").copy(branchedFrom = "parent", forkAfterRowId = 73L)
        val expected = mapOf(parent to local("parent"), left to local("left"), right to local("right"))
        val all = expected.keys.toList()
        for (first in all) {
            val rest = all - first
            for (tail in listOf(rest, rest.reversed())) {
                val rows = listOf(first) + tail
                val recent = linkedMapOf<String, DirectorySession>()
                rows.forEach { recent.putRecent(it) }
                assertEquals(3, recent.size)
                assertEquals(setOf(key("parent"), key("left"), key("right")), recent.values.map { it.storedSessionId }.toSet())
                val identity = SessionIdentityIndex.from(SessionDirectory(stored = rows))
                assertEquals(3, rows.map { identity.canonicalKey(it) }.distinct().size)
                val locals = rows.map { expected.getValue(it) }
                for ((remote, owner) in expected) {
                    assertEquals(remote.storedSessionId, identity.stableSidebarId(remote))
                    assertSame(owner, identity.findLocalSession(remote, locals))
                    assertNull(identity.findLocalSession(remote, locals.filterNot { it === owner }))
                    assertEquals(remote.storedSessionId, identity.findDirectoryEntry(owner)?.storedSessionId)
                    assertEquals(identity.canonicalKey(remote), identity.canonicalKey(owner))
                }
                val phantom = local("delete-only")
                assertNull(identity.findDirectoryEntry(phantom))
                assertNull(identity.findLocalSession(left, listOf(phantom)))
                assertNull(identity.findLocalSession("alpha", "delete-only", false, locals))
            }
        }
    }

    @Test
    fun sidebarGroupsOnlyConfirmedLinearSegmentsAndDeduplicatesRepeatedPhysicalForks() {
        val older = entry("root")
        val newest = entry("tip", "root").copy(lastActiveAt = 15L)
        val branch = entry("branch", "root").copy(branchedFrom = "root", forkAfterRowId = 20L)
        val sibling = entry("sibling", "root").copy(branchedFrom = "root", forkAfterRowId = 20L)
        val rows = listOf(older, newest, branch, sibling, branch.copy(title = "Renamed"))
        val recent = linkedMapOf<String, DirectorySession>()
        rows.forEach { recent.putRecent(it) }
        assertEquals(setOf(key("tip"), key("branch"), key("sibling")), recent.values.map { it.storedSessionId }.toSet())
        assertEquals(3, recent.size)
        val identity = SessionIdentityIndex.from(SessionDirectory(stored = recent.values.toList()))

        fun sidebar(item: DirectorySession): String =
            identity.sidebarDedupKey(
                SessionSidebarItem(
                    key = "session:${item.sessionId}",
                    title = item.title,
                    status = null,
                    selected = false,
                    lastActiveAt = item.lastActiveAt,
                    onSelect = {},
                    directoryEntry = item,
                    isFork = item.branchedFrom != null,
                ),
            )

        assertEquals(sidebar(older), sidebar(newest))
        assertEquals(3, rows.map(::sidebar).distinct().size)
    }

    @Test
    fun eachIndependentForkSignalWinsOverAnInheritedParentRoot() {
        val root = entry("base", aliases = setOf("via-row", "via-parent", "via-link"))
        val byRow = entry("via-row", "base").copy(forkAfterRowId = 17L)
        val byParent = entry("via-parent", "base").copy(branchedFrom = "base")
        val byLink = entry("via-link", "base").copy(archived = true)
        val link = SessionForkLink(key("base"), key("via-link"), "Base", "Branch")
        val identity =
            SessionIdentityIndex.from(
                SessionDirectory(stored = listOf(root, byRow, byParent)),
                archived = listOf(byLink),
                forkLinks = listOf(link),
            )
        val expected = listOf(root, byRow, byParent, byLink)
        assertEquals(4, expected.map { identity.canonicalKey(it) }.distinct().size)
        for (fork in expected.drop(1)) {
            val child = local(fork.storedSessionId.rawSessionId())
            assertEquals(fork.storedSessionId, identity.stableSidebarId(fork))
            assertNull(identity.findLocalSession(root, listOf(child)))
            assertEquals(fork.storedSessionId, identity.findDirectoryEntry(child)?.storedSessionId)
            assertNull(identity.findLocalSession(fork, listOf(local("base"))))
        }
    }

    @Test
    fun linearCompressionPreservesOneSidebarIdentityAcrossResumePhysicalAndConfirmedIds() {
        val tip = entry("tip", "root", aliases = setOf("middle")).copy(sessionId = key("resume"))
        val identity = index(tip)
        assertEquals(key("root"), identity.stableSidebarId(tip))
        for (id in listOf("root", "middle", "tip", "resume")) {
            assertEquals(identity.canonicalKey(tip), identity.canonicalKey("alpha", id))
        }
        val candidates =
            listOf(
                local("middle"),
                local("shell-a").apply { storedSessionId = "tip" },
                local("shell-b").apply { confirmedRealSid = "resume" },
            )
        for (candidate in candidates) {
            assertSame(candidate, identity.findLocalSession(tip, listOf(candidate)))
            assertEquals(tip.storedSessionId, identity.findDirectoryEntry(candidate)?.storedSessionId)
        }
        val shellA = local("middle").apply { input = "unsent A" }
        val shellB = local("root").apply { input = "unsent B" }
        assertNull(identity.findLocalSession("alpha", "tip", false, listOf(shellA, shellB)))
        assertEquals("unsent A", shellA.input)
        assertEquals("unsent B", shellB.input)
    }

    @Test
    fun aliasesAreScopedToProfileAndCannotAdoptLocalArchives() {
        val alpha = entry("tip", "base")
        val beta = entry("tip", "base", profile = "beta")
        val identity = index(alpha, beta)
        val privateCopy = local("tip").apply { placeholderSid = true }
        val other = local("tip", "beta")
        val mine = local("base")
        val locals = listOf(privateCopy, other, mine)
        assertNotEquals(identity.canonicalKey(alpha), identity.canonicalKey(beta))
        assertSame(mine, identity.findLocalSession(alpha, locals))
        assertSame(other, identity.findLocalSession(beta, locals))
        assertSame(privateCopy, identity.findLocalSession("alpha", "tip", true, locals))
        assertNull(identity.findLocalSession("alpha", "base", true, locals))
        assertNull(identity.findLocalSession("beta", "tip", false, listOf(mine, privateCopy)))
        assertNull(identity.findLocalSession("alpha", "tip", false, listOf(privateCopy, other)))
    }

    @Test
    fun ambiguousAliasesAndAliasesRemovedOnRefreshFailClosed() {
        val a = entry("one", aliases = setOf("old"))
        val b = entry("two", aliases = setOf("old"))
        val old = local("old")
        assertSame(old, index(a).findLocalSession(a, listOf(old)))
        for (identity in listOf(index(a, b), index(b, a))) {
            assertNull(identity.canonicalKey("alpha", "old"))
            assertNull(identity.findDirectoryEntry(old))
            assertNull(identity.findLocalSession(a, listOf(old)))
            assertNull(identity.findLocalSession(b, listOf(old)))
        }
        val refreshed = entry("one").copy(deletionLineage = setOf(key("old")))
        val current = index(refreshed)
        assertNull(current.findDirectoryEntry(old))
        assertNull(current.findLocalSession(refreshed, listOf(old)))
        assertNotEquals(current.canonicalKey(refreshed), current.canonicalKey("alpha", "old"))
    }

    @Test
    fun anArchivedCopyPreservesForkEvidenceFromTheActiveList() {
        val parent = entry("parent", aliases = setOf("child")).copy(lastActiveAt = 20L)
        val archived = entry("child", "parent").copy(archived = true)
        val childLocal = local("child").apply { sourceChannel = "desktop" }
        val parentLocal = local("parent").apply { sourceChannel = "desktop" }
        val readOnly = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
        val active = archived.copy(archived = false)
        for (branch in listOf(active.copy(branchedFrom = "parent"), active.copy(forkAfterRowId = 8L))) {
            for ((first, second) in listOf(branch to archived, archived to branch)) {
                val identity = SessionIdentityIndex.from(SessionDirectory(stored = listOf(parent, first)), listOf(second))
                assertEquals(readOnly, resolveSessionWritePolicy(childLocal, identity, emptyMap()))
                assertNotEquals(identity.canonicalKey(branch), identity.canonicalKey(parent))
                assertEquals(key("child"), identity.findDirectoryEntry(childLocal)?.storedSessionId)
                assertEquals(true, identity.findDirectoryEntry(childLocal)?.archived)
                assertNull(identity.findLocalSession(parent, listOf(childLocal)))
                assertEquals(parent, identity.findDirectoryEntry(parentLocal))
                assertEquals(SessionWritePolicy.Writable, resolveSessionWritePolicy(parentLocal, identity, emptyMap()))
            }
        }
    }

    @Test
    fun aNewerLinearRowMustNotMakeAnArchivedPhysicalHistoryWritable() {
        val root = entry("root", aliases = setOf("tip")).copy(lastActiveAt = 95L)
        val tip = entry("tip", "root").copy(lastActiveAt = 2L)
        val archived = tip.copy(archived = true)
        val readOnly = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
        for (active in listOf(listOf(root), listOf(root, tip), listOf(tip, root))) {
            val identity = SessionIdentityIndex.from(SessionDirectory(stored = active), listOf(archived))
            assertEquals(identity.canonicalKey(root), identity.canonicalKey(tip))
            for (editor in listOf(local("tip"), local("root").apply { storedSessionId = "tip" })) {
                editor.sourceChannel = "desktop"
                assertEquals(readOnly, resolveSessionWritePolicy(editor, identity, emptyMap()))
            }
            val otherBot = local("tip", "beta").apply { sourceChannel = "desktop" }
            assertEquals(SessionWritePolicy.Writable, resolveSessionWritePolicy(otherBot, identity, emptyMap()))
        }
    }

    @Test
    fun recentRowsRetainTheExplicitForkPairWhenItsUnmarkedDuplicateWasNewer() {
        val physical = key("child")
        val alias = key("branch")
        val parent = key("parent")
        val recent =
            entry("parent", aliases = setOf("child")).copy(
                title = "New title",
                lastActiveAt = 20L,
                storedSessionId = physical,
                deletionLineage = setOf(key("newer-segment")),
            )
        val explicit =
            entry("branch", aliases = setOf("child")).copy(
                storedSessionId = physical,
                running = true,
                pinned = true,
                branchedFrom = "parent",
                deletionLineage = setOf(key("older-segment")),
            )
        val keys = setOf(physical, alias)
        for (rows in listOf(listOf(recent, explicit), listOf(explicit, recent))) {
            val bucket = linkedMapOf<String, DirectorySession>()
            rows.forEach { bucket.putRecent(it, keys) }
            val actual = bucket.values.single()
            assertEquals(keys, actual.aliases)
            assertEquals(alias, actual.sessionId)
            assertEquals(physical, actual.lineageRootId)
            assertEquals("parent", actual.branchedFrom)
            assertEquals(recent.title, actual.title)
            assertEquals(recent.lastActiveAt, actual.lastActiveAt)
            assertEquals(true, actual.running)
            assertEquals(true, actual.pinned)
            assertEquals(recent.deletionLineage + explicit.deletionLineage + parent, actual.deletionLineage)
            val reloaded = index(actual)
            assertEquals(physical, reloaded.findDirectoryEntry("alpha", "branch")?.storedSessionId)
            assertNull(reloaded.findDirectoryEntry("alpha", "parent"))
        }
        val plain = linkedMapOf<String, DirectorySession>()
        plain.putRecent(recent)
        assertEquals(parent, plain.values.single().sessionId)
        assertEquals(setOf(parent, physical), plain.values.single().aliases)
    }

    @Test
    fun pagingCannotEraseArchiveOrExternalSourceEvidenceFromAnOlderCopyOfTheSameFork() {
        val branch = entry("child").copy(branchedFrom = "parent", running = true)
        val live = branch.copy(lastActiveAt = 20L, title = "Newer")
        val archived = branch.copy(source = "telegram", archived = true)
        for ((first, second) in listOf(live to archived, archived to live)) {
            val bucket = linkedMapOf<String, DirectorySession>()
            bucket.putRecent(first)
            bucket.putRecent(second)
            val merged = bucket.values.single()
            assertEquals(live.title, merged.title)
            assertEquals("telegram", merged.source)
            assertEquals(true, merged.archived)
            assertEquals(false, merged.running)
        }
    }
}
