package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Synthetic transport, real history, receipts, split state and composer transitions. No socket or Activity. */
class HermesSessionFuzzTest {
    private enum class Action {
        Toggle,
        Next,
        Focus,
        Older,
        LatePage,
        DesktopFiles,
        Replay,
        LostSteer,
        Disconnect,
        Reconnect,
        SwitchAccount,
        ColdStart,
    }

    @Test
    fun replayOfUnchangedTailDoesNotReopenExhaustedPagination() =
        runBlocking {
            val session = SessionState("chat").apply { sessionId = "shared-id" }
            val log = (1L..12L).map { SessionMessage("user", "same", serverId = it) }
            val offsets = mutableListOf<Int>()

            suspend fun older() =
                loadEarlierMessages(session) { _, offset ->
                    offsets += offset
                    val remaining = log.dropLast(offset)
                    HistoryPage(remaining.takeLast(4), remaining.size > 4)
                }

            val latest = HistoryPage(log.takeLast(4), true)
            session.applyLatestPage(latest)
            assertTrue(older())
            assertTrue(older())
            assertTrue(session.noMore)
            session.applyLatestPage(latest)
            assertFalse(older())
            assertEquals("refreshing the same suffix must not fetch offset 12", listOf(4, 8), offsets)
            assertTrue(session.noMore)
            assertEquals(12, session.serverLoaded)
            assertEquals((1L..12L).toList(), session.messages.map { it.serverId })
        }

    private data class Failure(
        val cause: Throwable,
        val prefix: List<Action>,
    ) {
        val signature = cause.javaClass.name to cause.stackTrace.firstOrNull { it.className.startsWith("app.hermes.") }
    }

    private class Group(
        var seed: Int,
        var example: Failure,
        var occurrences: Int = 1,
    )

    @Test
    fun deterministicSessionInterleavings() {
        runBlocking {
            val requested = System.getProperty("hermes.fuzz.seed") ?: System.getenv("HERMES_FUZZ_SEED")
            val count = (System.getProperty("hermes.fuzz.count") ?: System.getenv("HERMES_FUZZ_COUNT") ?: "50").toInt()
            require(count > 0)
            val seeds: Iterable<Int> = requested?.let { listOf(it.toInt()) } ?: (0 until count)
            val failures = linkedMapOf<Pair<String, StackTraceElement?>, Group>()
            var explored = 0
            for (seed in seeds) {
                explored++
                val random = Random(seed)
                val failure = replay(List(250) { Action.entries.random(random) }) ?: continue
                val group = failures[failure.signature]
                if (group == null) {
                    failures[failure.signature] = Group(seed, failure)
                } else {
                    group.occurrences++
                    if (failure.prefix.size < group.example.prefix.size) {
                        group.seed = seed
                        group.example = failure
                    }
                }
            }
            if (failures.isEmpty()) return@runBlocking
            val total = failures.values.sumOf { it.occurrences }
            val report = StringBuilder("$total/$explored failing seeds in ${failures.size} groups")
            for ((signature, group) in failures) {
                val trace = shrink(group.example)
                report.append("\n$signature x${group.occurrences}, -Dhermes.fuzz.seed=${group.seed}")
                report.append(" or HERMES_FUZZ_SEED=${group.seed}, trace=$trace")
            }
            val error = AssertionError(report.toString())
            failures.values.forEach { error.addSuppressed(it.example.cause) }
            throw error
        }
    }

    private suspend fun replay(actions: List<Action>): Failure? {
        var length = 0
        return try {
            val fixture = Fixture()
            for (action in actions) {
                length++
                fixture.step(action)
            }
            null
        } catch (failure: AssertionError) {
            Failure(failure, actions.take(length))
        } catch (failure: Exception) {
            Failure(failure, actions.take(length))
        }
    }

    /** One bounded descending pass per distinct failure, starting at its shortest observed failing prefix. */
    private suspend fun shrink(failure: Failure): List<Action> {
        var trace = failure.prefix
        var size = Integer.highestOneBit(trace.size)
        var remaining = 32
        while (size > 0 && remaining > 0) {
            var start = 0
            while (start < trace.size && remaining > 0) {
                remaining--
                val result = replay(trace.take(start) + trace.drop(start + size))
                if (result != null && result.signature == failure.signature) {
                    trace = result.prefix
                } else {
                    start += size
                }
            }
            size /= 2
        }
        return trace
    }

    // Specification in domain terms only. A continuously refreshed transcript is a suffix of a
    // monotonically growing server log. Distinct messages deliberately share the same body.
    private class Oracle {
        var first = 9L
        var last = 12L
        var pane: Int? = null
        var focused = false
        var paused = false
        var uncertain = false
        val files = mutableMapOf<String, Long>()
    }

    private class Fixture {
        private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        private val accounts = listOf("alice", "bob")
        private val models = accounts.associateWith { Oracle() }
        private var account = accounts.first()
        private val expected get() = models.getValue(account)
        private val panes = linkedSetOf(SplitSecondaryPane.KANBAN, SplitSecondaryPane.LIBRARY)
        private var split = SplitWorkspaceState(account)
        private var index = LibraryArtifactIndex(prefs, account)
        private val saved = mutableMapOf<String, String>()
        private val logs = accounts.associateWith { (1L..12L).map(::row).toMutableList() }
        private val log get() = logs.getValue(account)
        private var online = true
        private var session = open()

        private fun row(id: Long) = SessionMessage("user", "same", serverId = id)

        private fun open(): SessionState =
            SessionState(account).apply {
                botProfile = "rose"
                sessionId = "shared-id"
                val queue =
                    saved[account]?.let { ComposerQueue.decode(it) }
                        ?: ComposerQueue(entries = listOf(QueuedPrompt("pending", "pending-$account")))
                setSavedComposer(queue, "draft-$account")
                applyLatestPage(HistoryPage(log.takeLast(4), true), replaceExisting = true)
            }

        private fun reopen(switchAccount: Boolean) {
            saved[account] = session.queue.encode()
            if (switchAccount) {
                account = accounts.first { it != account }
                split = split.resetForAccountChange(account)
            } else {
                split = SplitWorkspaceState(account)
            }
            index = LibraryArtifactIndex(prefs, account)
            online = true
            session = open()
            expected.first = expected.last - 3
            expected.pane = null
            expected.focused = false
        }

        suspend fun step(action: Action) {
            when (action) {
                Action.Toggle -> {
                    split = split.toggle(panes)
                    expected.pane = if (expected.pane == null) 0 else null
                }
                Action.Next -> {
                    split = split.stepPane(1, panes)
                    expected.pane = expected.pane?.let { 1 - it }
                }
                Action.Focus -> {
                    split = split.withComposerFocus(!split.composerFocused)
                    expected.focused = !expected.focused
                }
                Action.Older -> older(stale = false)
                Action.LatePage -> older(stale = true)
                Action.DesktopFiles -> if (online) desktopFiles()
                Action.Replay -> if (online) refresh()
                Action.LostSteer -> if (online && !expected.uncertain) loseSteer()
                Action.Disconnect -> {
                    online = false
                    session.pauseLocalDispatch()
                    expected.paused = true
                }
                Action.Reconnect -> {
                    online = true
                    refresh()
                }
                Action.SwitchAccount -> reopen(switchAccount = true)
                Action.ColdStart -> reopen(switchAccount = false)
            }
            checkState()
        }

        private fun refresh() {
            session.applyLatestPage(HistoryPage(log.takeLast(4), true))
        }

        private suspend fun older(stale: Boolean) {
            val revision = session.accessRevision
            var calls = 0
            val canFetch = expected.first > 1L
            val inserted =
                runLoadMore(
                    host = session,
                    fetch = { offset ->
                        calls++
                        assertEquals(expected.last - expected.first + 1, offset.toLong())
                        if (!online) {
                            null
                        } else {
                            val available = log.dropLast(offset)
                            if (stale) {
                                session.holdForAccessLoss()
                                expected.paused = true
                            }
                            HistoryPage(available.takeLast(4), available.size > 4)
                        }
                    },
                    pageSize = 4,
                    stillValid = { revision == session.accessRevision },
                )
            assertEquals(if (canFetch) 1 else 0, calls)
            assertEquals(canFetch && online && !stale, inserted)
            if (canFetch && online && !stale) expected.first = maxOf(1L, expected.first - 4)
        }

        private fun loseSteer() {
            val prompt = QueuedPrompt("uncertain", "pending-$account", fromBubble = true)
            session.setSavedComposer(session.queue.copy(steering = SteeringPrompt(prompt, null)))
            session.holdForAccessLoss()
            expected.uncertain = true
            expected.paused = true
        }

        private fun desktopFiles() {
            val previous = index.all()
            val receipts =
                listOf("report.csv", "chart.csv").map { name ->
                    val id = requireNotNull(log.last().serverId) + 1
                    log.add(row(id))
                    expected.last++
                    expected.files[name] = expected.last
                    val path = "/work/$name"
                    val tool =
                        Part.Tool(
                            "write-$id",
                            "write_file",
                            "completed",
                            "",
                            """{"resolved_path":"$path","files_modified":["$path"],"bytes_written":$id}""",
                            1L,
                            false,
                            serverMessageId = id,
                        )
                    requireNotNull(ServerDelivery.from(tool)?.artifact("rose", "shared-id", "chat", id))
                }
            index.recordDeliveries(receipts)
            index.recordDeliveries(receipts.reversed() + previous)
            previous.forEach { assertFalse(index.currentReceipt(it)) }
            receipts.forEach { assertTrue(index.currentReceipt(it)) }
            refresh()
        }

        private fun checkState() {
            assertEquals(account, split.accountKey)
            assertEquals(expected.pane?.let { panes.elementAt(it) }, split.activePane)
            assertEquals(expected.focused, split.composerFocused)
            assertFalse(session.loadingMore)
            assertEquals(expected.first == 1L, session.noMore)
            assertEquals((expected.first..expected.last).toList(), session.messages.map { it.serverId })
            assertEquals(expected.last - expected.first + 1, session.serverLoaded.toLong())
            assertEquals("draft-$account", session.input)
            assertEquals(expected.paused, session.queue.paused)
            assertEquals(expected.uncertain, session.queue.awaitingReview)
            val ids = if (expected.uncertain) listOf("uncertain", "pending") else listOf("pending")
            assertEquals(ids, session.queue.entries.map { it.id })
            assertTrue(session.queue.entries.all { it.text == "pending-$account" })
            assertNull(session.queue.steering)
            if (expected.uncertain) {
                assertTrue(
                    session.queue.entries
                        .first()
                        .uncertain,
                )
                assertNull(session.resumableQueueHead())
            }
            val items = index.all()
            assertEquals(expected.files.size, items.size)
            assertEquals(expected.files, items.associate { it.title to it.messageId })
        }
    }
}
