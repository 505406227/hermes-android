package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class BotAvatarBookTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private var writable = true
    private val preferences = ChatReadingPositionStoreTest.InMemoryReadingPrefs { writable }

    @Test
    fun choicesSurviveReopeningAndRestoreOnlyRemovesOneBotsOwnFiles() =
        runBlocking {
            val dir = temporary.newFolder()
            val book = BotAvatarBook(preferences, dir)
            val other = BotAvatarBook(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), temporary.newFolder())
            for (id in listOf("first", "second")) {
                book.update(id) { old ->
                    val name = create("png").apply { writeText(id) }.name
                    old.copy(still = name, playback = AvatarPlayback.Always)
                }
            }
            val first = book.choice("first")
            val last = book.choice("second")
            assertFalse(first == last)
            assertEquals(first, BotAvatarBook(preferences, dir).choice("first"))
            assertEquals(AvatarSettings(), other.choice("first"))
            book.update("first") { AvatarSettings() }
            assertEquals(AvatarSettings(), BotAvatarBook(preferences, dir).choice("first"))
            assertEquals(last, book.choice("second"))
            assertEquals(last.files, dir.list().orEmpty().toSet())
        }

    @Test
    fun permissionLossWriteFailureAndPartialImportsKeepTheLastUsableChoice() =
        runBlocking {
            val dir = temporary.newFolder()
            val book = BotAvatarBook(preferences, dir)
            book.update("a") { it.copy(still = create("png").apply { writeText("original") }.name) }
            val before = book.choice("a")
            for (reason in listOf("failure", "revoked", "storage")) {
                var allowed = true
                val failed =
                    runCatching {
                        book.update("a", permitted = { allowed }) {
                            val file = create("png").apply { writeText("pending") }
                            if (reason == "failure") error("bad second photo")
                            if (reason == "revoked") allowed = false
                            if (reason == "storage") writable = false
                            it.copy(still = file.name)
                        }
                    }
                assertTrue(reason, failed.isFailure)
                assertEquals(before, book.choice("a"))
                assertEquals(before, BotAvatarBook(preferences, dir).choice("a"))
                assertEquals(before.files, dir.list().orEmpty().toSet())
                assertEquals("original", File(dir, requireNotNull(before.still)).readText())
            }
        }

    @Test
    fun aGrantRevokedDuringCommitMustNotPublishEvenAfterReopening() =
        runBlocking {
            val dir = temporary.newFolder()
            val revoked = AtomicBoolean(false)
            val revokeDuringCommit = AtomicBoolean(false)
            val prefs =
                ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                    if (revokeDuringCommit.get()) revoked.set(true)
                    true
                }
            val book = BotAvatarBook(prefs, dir)
            book.update("bot") { it.copy(still = create("png").apply { writeText("first") }.name) }
            val before = book.choice("bot")
            revokeDuringCommit.set(true)
            val change =
                runCatching {
                    book.update("bot", permitted = { !revoked.get() }) {
                        it.copy(still = create("png").apply { writeText("second") }.name)
                    }
                }
            assertTrue(change.isFailure)
            assertEquals(before, book.choice("bot"))
            assertEquals(before, BotAvatarBook(prefs, dir).choice("bot"))
            assertEquals(before.files, dir.list().orEmpty().toSet())
        }

    @Test
    fun aStaleBookCannotOverwriteANewerChoiceFromTheSameAccount() =
        runBlocking {
            val dir = temporary.newFolder()
            val old = BotAvatarBook(preferences, dir)
            val fresh = BotAvatarBook(preferences, dir)
            fresh.update("bot") { it.copy(still = create("png").apply { writeText("first") }.name) }
            val change = runCatching { old.update("bot") { it.copy(playback = AvatarPlayback.Always) } }
            assertTrue(change.isFailure)
            assertEquals(fresh.choice("bot"), BotAvatarBook(preferences, dir).choice("bot"))
            assertEquals(fresh.choice("bot").files, dir.list().orEmpty().toSet())
        }

    @Test
    fun cancelledOrSupersededReadersCannotResurrectAnOlderAvatar() =
        runBlocking {
            val dir = temporary.newFolder()
            val book = BotAvatarBook(preferences, dir)
            for (cancel in listOf(false, true)) {
                val started = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val slow =
                    async {
                        runCatching {
                            book.update("bot") {
                                val file = create("png").apply { writeText("late") }
                                started.complete(Unit)
                                resume.await()
                                it.copy(still = file.name)
                            }
                        }
                    }
                started.await()
                if (cancel) {
                    slow.cancelAndJoin()
                } else {
                    book.update("bot") { AvatarSettings() }
                    resume.complete(Unit)
                    assertTrue(slow.await().isFailure)
                }
                assertEquals(AvatarSettings(), BotAvatarBook(preferences, dir).choice("bot"))
                assertTrue(dir.list().isNullOrEmpty())
            }
        }
}
