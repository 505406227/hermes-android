package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun constructionWithPreloadScopeDefersPrefsAndDirectoryAccess() =
        runTest {
            val dir = temporary.newFolder()
            val prefsCalls = AtomicInteger(0)
            val dirCalls = AtomicInteger(0)
            val getAllCalls = AtomicInteger(0)
            val backing = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val stillName = "${UUID.randomUUID()}.png"
            val expected = AvatarSettings(still = stillName, playback = AvatarPlayback.Always)
            backing.edit().putString("gallery.bot", expected.encode()).commit()
            val counting = CountingPrefs(backing, getAllCalls)
            val preloadDispatcher = StandardTestDispatcher()
            val ioDispatcher = StandardTestDispatcher()
            val preloadScope = CoroutineScope(SupervisorJob() + preloadDispatcher)
            try {
                val book =
                    BotAvatarBook(
                        prefsProvider = {
                            prefsCalls.incrementAndGet()
                            counting
                        },
                        directoryProvider = {
                            dirCalls.incrementAndGet()
                            dir
                        },
                        preloadScope = preloadScope,
                        ioDispatcher = ioDispatcher,
                    )
                assertEquals(0, prefsCalls.get())
                assertEquals(0, dirCalls.get())
                assertEquals(0, getAllCalls.get())

                preloadDispatcher.scheduler.runCurrent()
                assertEquals(0, prefsCalls.get())
                assertEquals(0, dirCalls.get())
                assertEquals(0, getAllCalls.get())

                ioDispatcher.scheduler.runCurrent()
                assertEquals(1, prefsCalls.get())
                assertEquals(0, dirCalls.get())
                assertEquals(1, getAllCalls.get())
                assertEquals(AvatarSettings(), book.choice("bot"))

                preloadDispatcher.scheduler.runCurrent()
                assertEquals(expected, book.choice("bot"))
                book.close()
            } finally {
                preloadScope.cancel()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun updateWhilePreloadPausedWaitsAndPreservesFieldsAndLatePreloadNeverOverwrites() =
        runTest {
            val dir = temporary.newFolder()
            val existingBot = "${UUID.randomUUID()}.png"
            val existingOther = "${UUID.randomUUID()}.png"
            File(dir, existingBot).writeText("bot")
            File(dir, existingOther).writeText("other")
            val initialBot = AvatarSettings(still = existingBot, playback = AvatarPlayback.Working)
            val initialOther = AvatarSettings(still = existingOther, playback = AvatarPlayback.Static)
            val backing = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            backing
                .edit()
                .putString("gallery.bot", initialBot.encode())
                .putString("gallery.other", initialOther.encode())
                .commit()

            val preloadDispatcher = StandardTestDispatcher()
            val ioDispatcher = StandardTestDispatcher()
            val preloadScope = CoroutineScope(SupervisorJob() + preloadDispatcher)
            val callerScope = CoroutineScope(SupervisorJob() + preloadDispatcher)
            try {
                val book =
                    BotAvatarBook(
                        prefsProvider = { backing },
                        directoryProvider = { dir },
                        preloadScope = preloadScope,
                        ioDispatcher = ioDispatcher,
                    )
                val save =
                    callerScope.async {
                        book.update("bot") { old -> old.copy(playback = AvatarPlayback.Always) }
                    }
                preloadDispatcher.scheduler.runCurrent()
                assertFalse(save.isCompleted)

                drainSchedulers(preloadDispatcher, ioDispatcher) { save.isCompleted }
                assertTrue(save.isCompleted)
                save.await()

                val updatedBot = initialBot.copy(playback = AvatarPlayback.Always)
                assertEquals(updatedBot, book.choice("bot"))
                assertEquals(updatedBot, BotAvatarBook(backing, dir).choice("bot"))

                // Late preload snapshots must never overwrite a newer save or resurrect a deleted profile.
                book.publishEntries(mapOf("bot" to initialBot), isActive = true)
                assertEquals(updatedBot, book.choice("bot"))

                val delete = callerScope.async { book.update("other") { AvatarSettings() } }
                drainSchedulers(preloadDispatcher, ioDispatcher) { delete.isCompleted }
                assertTrue(delete.isCompleted)
                delete.await()
                assertEquals(AvatarSettings(), book.choice("other"))

                book.publishEntries(mapOf("other" to initialOther), isActive = true)
                assertEquals(AvatarSettings(), book.choice("other"))
                book.close()
            } finally {
                callerScope.cancel()
                preloadScope.cancel()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun loadFailureDuringPreloadRetriesOnceInUpdateAndPreservesExistingFields() =
        runTest {
            val dir = temporary.newFolder()
            val existing = "${UUID.randomUUID()}.png"
            File(dir, existing).writeText("existing")
            val initial = AvatarSettings(still = existing, playback = AvatarPlayback.Static)
            val backing = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            backing.edit().putString("gallery.bot", initial.encode()).commit()
            val prefsCalls = AtomicInteger(0)
            val getAllCalls = AtomicInteger(0)
            val counting = CountingPrefs(backing, getAllCalls)
            val preloadDispatcher = StandardTestDispatcher()
            val ioDispatcher = StandardTestDispatcher()
            val preloadScope = CoroutineScope(SupervisorJob() + preloadDispatcher)
            val callerScope = CoroutineScope(SupervisorJob() + preloadDispatcher)
            try {
                val book =
                    BotAvatarBook(
                        prefsProvider = {
                            if (prefsCalls.incrementAndGet() == 1) error("transient read failure")
                            counting
                        },
                        directoryProvider = { dir },
                        preloadScope = preloadScope,
                        ioDispatcher = ioDispatcher,
                    )
                drainSchedulers(preloadDispatcher, ioDispatcher)
                assertEquals(1, prefsCalls.get())
                assertEquals(0, getAllCalls.get())
                assertEquals(AvatarSettings(), book.choice("bot"))

                val save = callerScope.async { book.update("bot") { old -> old.copy(playback = AvatarPlayback.Always) } }
                drainSchedulers(preloadDispatcher, ioDispatcher) { save.isCompleted }
                save.await()

                assertEquals(2, prefsCalls.get())
                // awaitLoaded() reads prefs.all once; commitOrRestore() snapshots prefs.all once for rollback.
                assertEquals(2, getAllCalls.get())
                assertEquals(initial.copy(playback = AvatarPlayback.Always), book.choice("bot"))

                val secondSave = callerScope.async { book.update("bot") { old -> old.copy(playback = AvatarPlayback.Working) } }
                drainSchedulers(preloadDispatcher, ioDispatcher) { secondSave.isCompleted }
                secondSave.await()
                assertEquals(2, prefsCalls.get())
                assertEquals(3, getAllCalls.get())
                assertEquals(initial.copy(playback = AvatarPlayback.Working), book.choice("bot"))
                book.close()
            } finally {
                callerScope.cancel()
                preloadScope.cancel()
            }
        }

    @Test
    fun closeOrScopeCancelMidPreloadDiscardsLateResultsAndFailsClosedWithoutTouchingDisk() =
        runBlocking {
            for (useClose in listOf(false, true)) {
                val dir = temporary.newFolder()
                val existing = "${UUID.randomUUID()}.png"
                File(dir, existing).writeText("existing")
                val initial = AvatarSettings(still = existing, playback = AvatarPlayback.Working)
                val backing = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                backing.edit().putString("gallery.bot", initial.encode()).commit()

                val preloadEntered = CountDownLatch(1)
                val releasePreload = CountDownLatch(1)
                val updateEntered = CountDownLatch(1)
                val dirCalls = AtomicInteger(0)
                val executor = Executors.newSingleThreadExecutor()
                val ioDispatcher = executor.asCoroutineDispatcher()
                val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val gated =
                        CountingPrefs(backing, AtomicInteger(0)) {
                            preloadEntered.countDown()
                            releasePreload.await(5, TimeUnit.SECONDS)
                        }
                    val book =
                        BotAvatarBook(
                            prefsProvider = { gated },
                            directoryProvider = {
                                dirCalls.incrementAndGet()
                                dir
                            },
                            preloadScope = preloadScope,
                            ioDispatcher = ioDispatcher,
                        )
                    assertTrue(preloadEntered.await(5, TimeUnit.SECONDS))

                    val inFlight =
                        async(Dispatchers.Default) {
                            runCatching {
                                book.update(
                                    "bot",
                                    permitted = {
                                        updateEntered.countDown()
                                        true
                                    },
                                ) { old ->
                                    val file = create("png").apply { writeText("new") }
                                    old.copy(still = file.name, playback = AvatarPlayback.Always)
                                }
                            }
                        }
                    assertTrue(updateEntered.await(5, TimeUnit.SECONDS))
                    if (useClose) book.close() else preloadScope.cancel()
                    releasePreload.countDown()

                    val outcome = inFlight.await()
                    assertTrue("Expected failure when useClose=$useClose", outcome.isFailure)
                    assertEquals(AvatarSettings(), book.choice("bot"))
                    assertEquals(0, dirCalls.get())
                    assertEquals(initial.encode(), backing.getString("gallery.bot", null))
                    assertEquals(setOf(existing), dir.list().orEmpty().toSet())
                } finally {
                    releasePreload.countDown()
                    preloadScope.cancel()
                    executor.shutdown()
                    executor.awaitTermination(5, TimeUnit.SECONDS)
                }
            }
        }

    @Test
    fun closeDuringCommitRollsBackDiskAndDeletesNewFile() =
        runBlocking {
            val dir = temporary.newFolder()
            val closeDuringCommit = AtomicBoolean(false)
            lateinit var book: BotAvatarBook
            val prefs =
                ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                    if (closeDuringCommit.get()) book.close()
                    true
                }
            book = BotAvatarBook(prefs, dir)
            book.update("bot") { it.copy(still = create("png").apply { writeText("first") }.name) }
            val before = book.choice("bot")

            closeDuringCommit.set(true)
            val result =
                runCatching {
                    book.update("bot") {
                        it.copy(still = create("png").apply { writeText("second") }.name)
                    }
                }
            assertTrue(result.isFailure)
            assertEquals(AvatarSettings(), book.choice("bot"))
            assertEquals(before, BotAvatarBook(prefs, dir).choice("bot"))
            assertEquals(before.files, dir.list().orEmpty().toSet())
        }

    @Test
    fun failedRollbackWhenCommitReturnsFalseKeepsNextAndPriorFiles() =
        runBlocking {
            val dir = temporary.newFolder()
            val armed = AtomicBoolean(false)
            val armedCommits = AtomicInteger(0)
            lateinit var book: BotAvatarBook
            // Once armed: commit 1 writes `next` (closing the book), commit 2 is the rollback write returning false,
            // and commit 3 is commitOrRestore's internal restore of `next`.
            val prefs =
                ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                    if (!armed.get()) return@InMemoryReadingPrefs true
                    when (armedCommits.incrementAndGet()) {
                        1 -> {
                            book.close()
                            true
                        }
                        2 -> false
                        else -> true
                    }
                }
            book = BotAvatarBook(prefs, dir)
            book.update("bot") { it.copy(still = create("png").apply { writeText("first") }.name) }
            val prior = book.choice("bot")

            armed.set(true)
            var next = AvatarSettings()
            val result =
                runCatching {
                    book.update("bot") {
                        val created = it.copy(still = create("png").apply { writeText("second") }.name)
                        next = created
                        created
                    }
                }
            assertTrue(result.isFailure)
            assertEquals("头像已写入但未能撤销，请重新打开查看", result.exceptionOrNull()?.message)
            assertEquals(3, armedCommits.get())
            assertEquals(next, BotAvatarBook(prefs, dir).choice("bot"))
            assertEquals(prior.files + next.files, dir.list().orEmpty().toSet())
            assertEquals("first", File(dir, requireNotNull(prior.still)).readText())
            assertEquals("second", File(dir, requireNotNull(next.still)).readText())
        }

    @Test
    fun failedRollbackOnConcurrentWriteRaceKeepsStoredNextAndPriorFiles() =
        runBlocking {
            val dir = temporary.newFolder()
            val thirdName = "${UUID.randomUUID()}.png"
            File(dir, thirdName).writeText("third")
            val third = AvatarSettings(still = thirdName, playback = AvatarPlayback.Always)
            val raceOnCommit = AtomicBoolean(false)
            lateinit var prefs: ChatReadingPositionStoreTest.InMemoryReadingPrefs
            lateinit var book: BotAvatarBook
            prefs =
                ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                    if (raceOnCommit.compareAndSet(true, false)) {
                        book.close()
                        prefs.edit().putString("gallery.bot", third.encode()).commit()
                    }
                    true
                }
            book = BotAvatarBook(prefs, dir)
            book.update("bot") { it.copy(still = create("png").apply { writeText("first") }.name) }
            val prior = book.choice("bot")

            raceOnCommit.set(true)
            var next = AvatarSettings()
            val result =
                runCatching {
                    book.update("bot") {
                        val created = it.copy(still = create("png").apply { writeText("second") }.name)
                        next = created
                        created
                    }
                }
            assertTrue(result.isFailure)
            assertEquals("头像已写入但未能撤销，请重新打开查看", result.exceptionOrNull()?.message)
            assertEquals(third, BotAvatarBook(prefs, dir).choice("bot"))
            assertEquals(third.files + next.files + prior.files, dir.list().orEmpty().toSet())
            assertEquals("first", File(dir, requireNotNull(prior.still)).readText())
            assertEquals("second", File(dir, requireNotNull(next.still)).readText())
            assertEquals("third", File(dir, thirdName).readText())
        }

    @Test
    fun failedRollbackWhenRollbackThrowsKeepsNextAndPriorFiles() =
        runBlocking {
            val dir = temporary.newFolder()
            val closeOnCommit = AtomicBoolean(false)
            val throwOnGetString = AtomicBoolean(false)
            lateinit var book: BotAvatarBook
            val backing =
                ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                    if (closeOnCommit.get()) {
                        book.close()
                        throwOnGetString.set(true)
                    }
                    true
                }
            val prefs =
                object : SharedPreferences by backing {
                    override fun getString(
                        key: String?,
                        defValue: String?,
                    ): String? {
                        if (throwOnGetString.get()) error("rollback read failure")
                        return backing.getString(key, defValue)
                    }
                }
            book = BotAvatarBook(prefs, dir)
            book.update("bot") { it.copy(still = create("png").apply { writeText("first") }.name) }
            val prior = book.choice("bot")

            closeOnCommit.set(true)
            var next = AvatarSettings()
            val result =
                runCatching {
                    book.update("bot") {
                        val created = it.copy(still = create("png").apply { writeText("second") }.name)
                        next = created
                        created
                    }
                }
            assertTrue(result.isFailure)
            assertEquals("头像已写入但未能撤销，请重新打开查看", result.exceptionOrNull()?.message)
            assertEquals(next, BotAvatarBook(backing, dir).choice("bot"))
            assertEquals(prior.files + next.files, dir.list().orEmpty().toSet())
            assertEquals("first", File(dir, requireNotNull(prior.still)).readText())
            assertEquals("second", File(dir, requireNotNull(next.still)).readText())
        }

    @Test
    fun permittedThrowsAfterSaveAndRollbackSucceedsRestoresPriorAndCleansNextFile() =
        runBlocking {
            val dir = temporary.newFolder()
            val armed = AtomicBoolean(false)
            val throwPermitted = AtomicBoolean(false)
            val boom = IllegalStateException("permission check exploded")
            val prefs =
                ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                    if (armed.get()) throwPermitted.set(true)
                    true
                }
            val book = BotAvatarBook(prefs, dir)
            book.update("bot") { it.copy(still = create("png").apply { writeText("first") }.name) }
            val prior = book.choice("bot")

            armed.set(true)
            val result =
                runCatching {
                    book.update("bot", permitted = { if (throwPermitted.get()) throw boom else true }) {
                        it.copy(still = create("png").apply { writeText("second") }.name)
                    }
                }
            assertTrue(result.isFailure)
            val thrown = checkNotNull(result.exceptionOrNull())
            assertTrue("Expected IllegalStateException(${boom.message}), got $thrown", thrown is IllegalStateException)
            assertEquals(boom.message, thrown.message)
            assertTrue(thrown.suppressed.isEmpty())
            assertEquals(prior, book.choice("bot"))
            assertEquals(prior, BotAvatarBook(prefs, dir).choice("bot"))
            assertEquals(prior.files, dir.list().orEmpty().toSet())
            assertEquals("first", File(dir, requireNotNull(prior.still)).readText())
        }

    @Test
    fun permittedThrowsAfterSaveAndFailedRollbackKeepsNextFileAndAttachesSuppressedFailure() =
        runBlocking {
            val dir = temporary.newFolder()
            val armed = AtomicBoolean(false)
            val armedCommits = AtomicInteger(0)
            val throwPermitted = AtomicBoolean(false)
            val boom = IllegalStateException("permission check exploded")
            // Once armed: commit 1 writes `next`, commit 2 is rollback returning false,
            // and commit 3 is commitOrRestore's internal restore of `next`.
            val prefs =
                ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                    if (!armed.get()) return@InMemoryReadingPrefs true
                    when (armedCommits.incrementAndGet()) {
                        1 -> {
                            throwPermitted.set(true)
                            true
                        }
                        2 -> false
                        else -> true
                    }
                }
            val book = BotAvatarBook(prefs, dir)
            book.update("bot") { it.copy(still = create("png").apply { writeText("first") }.name) }
            val prior = book.choice("bot")

            armed.set(true)
            var next = AvatarSettings()
            val result =
                runCatching {
                    book.update("bot", permitted = { if (throwPermitted.get()) throw boom else true }) {
                        val created = it.copy(still = create("png").apply { writeText("second") }.name)
                        next = created
                        created
                    }
                }
            assertTrue(result.isFailure)
            val thrown = checkNotNull(result.exceptionOrNull())
            assertTrue("Expected IllegalStateException, got $thrown", thrown is IllegalStateException)
            assertEquals("头像已写入但未能撤销，请重新打开查看", thrown.message)
            val cause = checkNotNull(thrown.cause)
            assertTrue("Expected IllegalStateException(${boom.message}), got $cause", cause is IllegalStateException)
            assertEquals(boom.message, cause.message)
            assertEquals(3, armedCommits.get())
            assertEquals(prior, book.choice("bot"))
            assertEquals(next, BotAvatarBook(prefs, dir).choice("bot"))
            assertEquals(prior.files + next.files, dir.list().orEmpty().toSet())
            assertEquals("first", File(dir, requireNotNull(prior.still)).readText())
            assertEquals("second", File(dir, requireNotNull(next.still)).readText())
        }

    @Test
    fun permittedReturnsFalseAfterSaveAndRollbackThrowsKeepsNextFile() =
        runBlocking {
            val dir = temporary.newFolder()
            val armed = AtomicBoolean(false)
            val revoked = AtomicBoolean(false)
            val throwOnGetString = AtomicBoolean(false)
            val backing =
                ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                    if (armed.get()) {
                        revoked.set(true)
                        throwOnGetString.set(true)
                    }
                    true
                }
            val prefs =
                object : SharedPreferences by backing {
                    override fun getString(
                        key: String?,
                        defValue: String?,
                    ): String? {
                        if (throwOnGetString.get()) throw RuntimeException("rollback exploded")
                        return backing.getString(key, defValue)
                    }
                }
            val book = BotAvatarBook(prefs, dir)
            book.update("bot") { it.copy(still = create("png").apply { writeText("first") }.name) }
            val prior = book.choice("bot")

            armed.set(true)
            var next = AvatarSettings()
            val result =
                runCatching {
                    book.update("bot", permitted = { !revoked.get() }) {
                        val created = it.copy(still = create("png").apply { writeText("second") }.name)
                        next = created
                        created
                    }
                }
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertEquals("头像已写入但未能撤销，请重新打开查看", result.exceptionOrNull()?.message)
            assertEquals(prior, book.choice("bot"))
            assertEquals(next, BotAvatarBook(backing, dir).choice("bot"))
            assertEquals(prior.files + next.files, dir.list().orEmpty().toSet())
            assertEquals("first", File(dir, requireNotNull(prior.still)).readText())
            assertEquals("second", File(dir, requireNotNull(next.still)).readText())
        }

    @OptIn(ExperimentalCoroutinesApi::class)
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

    private class CountingPrefs(
        private val delegate: SharedPreferences,
        private val getAllCalls: AtomicInteger,
        private val onGetAll: () -> Unit = {},
    ) : SharedPreferences by delegate {
        override fun getAll(): MutableMap<String, *> {
            getAllCalls.incrementAndGet()
            onGetAll()
            return delegate.all
        }
    }
}
