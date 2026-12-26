package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the wire parser and pagination, before any sidebar or local-session index can repair the projection. */
class SessionDirectoryProjectionTest {
    private val profile = "writer"

    private fun key(raw: String) = profileSessionKey(profile, raw)

    private fun row(
        id: String,
        root: String = id,
        time: Long = 20L,
    ) = JSONObject()
        .put("id", id)
        .put("profile", profile)
        .put("source", "desktop")
        .put("title", "同一标题")
        .put("message_count", 2)
        .put("started_at", time)
        .put("last_active", time)
        .put("_lineage_root_id", root)

    private fun fork(id: String) =
        row(id, "parent")
            .put("_branched_from", "parent")
            .put("_fork_after_row_id", 71L)

    private fun page(
        rows: List<JSONObject>,
        offset: Int = 0,
        total: Int = rows.size,
    ) = JSONObject()
        .put("limit", DIRECTORY_LIMIT)
        .put("offset", offset)
        .put("total", total)
        .put("sessions", JSONArray(rows))

    private fun physical(rows: List<DirectorySession>) = rows.map { it.storedSessionId.rawSessionId() }.sorted()

    @Test
    fun aPinnedSpilloverAndTheNextWindowCannotSwallowSiblingsOrMoveTheirPinToTheParent() =
        runTest {
            val parent = row("parent", time = 45L)
            val left = fork("left").put("pinned", true)
            val right = fork("right")
            val hidden = List(DIRECTORY_LIMIT - 1) { row("ignored-$it").put("hidden", true) }
            val offsets = mutableListOf<Int>()
            val previews = mutableListOf<List<DirectorySession>>()
            val final =
                loadRecentDirectory(profile, preview = { previews += it }) { offset ->
                    offsets += offset
                    val total = DIRECTORY_LIMIT + 2
                    when (offset) {
                        0 -> page(listOf(parent) + hidden + left, 0, total)
                        DIRECTORY_LIMIT -> page(listOf(right, left), offset, total)
                        else -> error("Unexpected offset $offset")
                    }
                }.page.getOrThrow()
            assertEquals(listOf(0, DIRECTORY_LIMIT), offsets)
            assertEquals(listOf("left", "parent"), physical(previews.single()))
            assertEquals(listOf("left", "parent", "right"), physical(final))
            assertEquals(listOf("left"), physical(final.filter { it.pinned }))
            assertEquals(listOf("left", "right"), physical(final.filter { it.forkAfterRowId == 71L }))
            assertEquals("parent", final.first().storedSessionId.rawSessionId())
        }

    @Test
    fun anArchivedForkAndALiveSiblingKeepTheirOwnActivityEvenWithOnlyOneForkSignal() =
        runTest {
            val parent = row("parent")
            val archived = row("archived", "parent").put("_branched_from", "parent").put("archived", true)
            val active = row("active", "parent").put("_fork_after_row_id", 71L)
            val rows = listOf(active, parent, archived)
            for (order in listOf(rows, rows.reversed())) {
                val entries = loadRecentDirectory(profile, DirectoryArchivedMode.INCLUDE) { page(order) }.page.getOrThrow()
                assertEquals(listOf("active", "archived", "parent"), physical(entries))
                assertEquals(listOf("archived"), physical(entries.filter { it.archived }))
                val busy = mapOf(key("parent") to NativeSessionActivity.Waiting)
                val root = entries.single { it.storedSessionId == key("parent") }
                assertEquals(NativeSessionActivity.Waiting, root.activityIn(busy))
                for (branch in entries - root) {
                    assertFalse(key("parent") in branch.aliases)
                    assertNull(branch.activityIn(busy))
                }
                val visible = loadRecentDirectory(profile) { page(order) }.page.getOrThrow()
                assertEquals(listOf("active", "parent"), physical(visible))
                val past = loadRecentDirectory(profile, DirectoryArchivedMode.ONLY) { page(order) }.page.getOrThrow()
                assertEquals(listOf("archived"), physical(past))
            }
        }

    @Test
    fun destructiveReviewMetadataCannotJoinSiblingsOrInheritParentActivity() =
        runTest {
            val left = fork("left").put("_lineage_ids", JSONArray(listOf("parent", "right", "left")))
            val right = fork("right")
            val parsed = requireNotNull(left.directorySession(profile))
            assertTrue(key("right") in parsed.deletionLineage)
            assertFalse(key("right") in parsed.allKnownKeys())
            assertNull(parsed.activityIn(mapOf(key("parent") to NativeSessionActivity.Working)))
            for (order in listOf(listOf(left, right), listOf(right, left))) {
                val entries = loadRecentDirectory(profile) { page(order) }.page.getOrThrow()
                assertEquals(listOf("left", "right"), physical(entries))
                val existing = entries.single { it.storedSessionId == key("left") }
                assertNull(existing.activityIn(mapOf(key("right") to NativeSessionActivity.Working)))
            }
        }

    @Test
    fun aLinearCompressionStillConvergesOnTheTipWhenTheOlderRootHasANewerTimestamp() =
        runTest {
            val root = row("root", time = 56L).put("pinned", true)
            val tip = row("tip", "root").put("_lineage_ids", JSONArray(listOf("root", "older", "tip")))
            for (order in listOf(listOf(tip, root), listOf(root, tip))) {
                val entries = loadRecentDirectory(profile) { page(order) }.page.getOrThrow()
                val current = entries.single()
                assertEquals(key("tip"), current.storedSessionId)
                assertEquals(key("root"), current.lineageRootId)
                assertEquals(setOf(key("tip"), key("root")), current.aliases)
                assertFalse(key("older") in current.allKnownKeys())
                assertTrue(key("older") in current.deletionLineage)
                assertTrue(current.pinned)
                assertEquals(56_000L, current.lastActiveAt)
            }
        }

    @Test
    fun aForeignRowOrRepeatedWindowNeverPublishesACompletePageAndCancellationEscapes() =
        runTest {
            val other = row("shared").put("profile", "other")
            val wrong = loadRecentDirectory(profile) { page(listOf(row("shared"), other)) }
            assertTrue(wrong.page.isFailure)
            val requests = mutableListOf<Int>()
            val repeated =
                loadRecentDirectory(profile) { offset ->
                    requests += offset
                    page(listOf(row("repeat")), offset, total = 4)
                }
            assertTrue(repeated.page.isFailure)
            assertEquals(listOf(0, 1), requests)
            val stop = CancellationException("user closed the drawer")
            val error = runCatching { loadRecentDirectory(profile) { throw stop } }.exceptionOrNull()
            assertTrue(error === stop)
        }
}
