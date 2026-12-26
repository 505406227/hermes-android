package app.hermes.android

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeliveryReceiptConvergenceTest {
    private val account = "library-device"
    private val storage = botPreferencePrefix(account) + "items_v1"
    private val proof = HistoryWriteProof.compute(7L, "a\n")
    private val strong = requireNotNull(proof.forSize(3L))

    private fun receipt(
        row: Long = 9L,
        profile: String = "rose",
        session: String = "stored",
    ): SafeLibraryArtifact {
        val tool =
            Part.Tool(
                "call",
                "write_file",
                "completed",
                "",
                """{"resolved_path":"/work/item.csv","files_modified":["/work/item.csv"],"bytes_written":3}""",
                1L,
                false,
                serverMessageId = row,
            )
        return requireNotNull(ServerDelivery.from(tool)?.artifact(profile, session, "Budget", 10L))
    }

    private fun SafeLibraryArtifact.pathOnly() = copy(id = requireNotNull(deliveryReference()).pathKey)

    // Produce each valid row through the real encoder. Only the coexistence of both
    // generations on disk is simulated. The public recording API starts with one.
    private fun snapshot(vararg items: SafeLibraryArtifact): ChatReadingPositionStoreTest.InMemoryReadingPrefs {
        val rows = JSONArray()
        for (item in items) {
            val source = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            assertTrue(LibraryArtifactIndex(source, account).recordDeliveries(listOf(item)))
            rows.put(JSONArray(requireNotNull(source.getString(storage, null))).getJSONObject(0))
        }
        return ChatReadingPositionStoreTest.InMemoryReadingPrefs().apply {
            assertTrue(edit().putString(storage, rows.toString()).commit())
        }
    }

    private fun LibraryArtifactIndex.resolve(reply: SafeLibraryArtifact) =
        all()
            .singleOrNull {
                it.sameDeliveryAs(reply)
            }?.takeIf(::currentReceipt)

    @Test
    fun reindexAfterScrollConvergesBothIdOrdersAndPreservesEitherStarAndTheStrongerProof() {
        val reply = receipt()
        val confirmed = reply.copy(writeDigest = strong)
        for (pathFirst in listOf(true, false)) {
            for (pathStarred in listOf(true, false)) {
                val path = reply.pathOnly().copy(kept = pathStarred, writeDigest = proof.original)
                val current = reply.copy(kept = !pathStarred)
                val prefs = if (pathFirst) snapshot(path, current) else snapshot(current, path)
                val view = LibraryArtifactIndex(prefs, account)
                assertNull(view.resolve(confirmed))
                val revision = view.change
                val writer = LibraryArtifactIndex(prefs, account)
                assertTrue(writer.recordDeliveries(listOf(confirmed)))
                assertTrue(view.change > revision)
                assertNotNull(view.resolve(confirmed))
                assertEquals(view.resolve(confirmed), view.resolve(reply))
                assertFalse(writer.recordDeliveries(listOf(reply, path)))
                val reopened = LibraryArtifactIndex(prefs, account)
                val saved = reopened.all().single()
                assertTrue(saved.kept)
                assertEquals(strong, saved.writeDigest)
                assertEquals(saved, reopened.resolve(reply))
                assertFalse(reopened.currentReceipt(reply))
            }
        }
    }

    @Test
    fun aPartialRefreshCannotReplaceTheProofAlreadyPresentOnTheOtherId() {
        val reply = receipt()
        val confirmed = reply.copy(writeDigest = strong)
        for (pathHasProof in listOf(true, false)) {
            val path = (if (pathHasProof) confirmed else reply).pathOnly()
            val current = (if (pathHasProof) reply else confirmed).copy(kept = true)
            val prefs = snapshot(path, current)
            val writer = LibraryArtifactIndex(prefs, account)
            writer.recordDeliveries(listOf(reply))
            val reopened = LibraryArtifactIndex(prefs, account)
            val saved = reopened.all().single()
            assertEquals(strong, saved.writeDigest)
            assertTrue(saved.kept)
            assertEquals(saved, reopened.resolve(confirmed))
            assertFalse(reopened.currentReceipt(reply))
        }
    }

    @Test
    fun identicalPathInAnotherSessionOrBotAndLaterWritesKeepTheirOwnHistoryAndStars() {
        val old = receipt().pathOnly().copy(kept = true)
        val next = receipt(row = 12L)
        val otherBot = receipt(profile = "lily").pathOnly().copy(kept = true)
        val otherSession = receipt(session = "fork")
        val prefs = snapshot(old, otherBot, otherSession)
        val writer = LibraryArtifactIndex(prefs, account)
        assertTrue(writer.recordDeliveries(listOf(next)))
        assertFalse(writer.recordDeliveries(listOf(old)))
        val reopened = LibraryArtifactIndex(prefs, account)
        assertEquals(setOf(old, next, otherBot, otherSession), reopened.all().toSet())
        assertNull(reopened.resolve(old))
        for (item in listOf(next, otherBot, otherSession)) assertEquals(item, reopened.resolve(item))
    }

    @Test
    fun divergentEvidenceNeverSelectsOneArbitraryCopyForAnUnverifiedReply() {
        val reply = receipt()
        val original = reply.pathOnly().copy(writeDigest = strong, kept = true)
        val divergent = reply.copy(writeDigest = HistoryWriteProof.compute(7L, "b\n").forSize(3L))
        assertNotNull(divergent.writeDigest)
        val prefs = snapshot(original, divergent)
        val index = LibraryArtifactIndex(prefs, account)
        index.recordDeliveries(listOf(reply))
        val reopened = LibraryArtifactIndex(prefs, account)
        assertNull(reopened.resolve(reply))
        assertTrue(reopened.all().any { it.kept && it.writeDigest == strong })
    }
}
