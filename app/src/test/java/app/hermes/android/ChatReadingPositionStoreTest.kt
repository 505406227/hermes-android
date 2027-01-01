package app.hermes.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ChatReadingPositionStoreTest {
    @Test
    fun reflowKeepsTheSameParagraphCharacterAfterFoldingAndRestart() {
        val row = ReadingRow("assistant", 87, "a", 10)
        val part = readingBodyKey(0, "篇幅很长的讲解")
        val line = ReadingLine(56, 1003, 860, 30)
        val old = ReadingMark(row, part, 320, 1200, line)
        val prefs = InMemoryReadingPrefs()
        val saved = ChatReadingPosition(listOf(old), 1195)
        ChatReadingPositionStore(prefs, "account").save("bot", "thread", saved)
        val restored = requireNotNull(ChatReadingPositionStore(prefs, "account").read("bot", "thread"))
        assertEquals(saved, restored)
        val current = old.copy(top = 50, height = 3000, line = null)
        val repeated = current.copy(row = row.copy(server = 86))
        // The same character is now half way down a taller line with earlier text wrapped anew.
        val next = ReadingLine(56, 999, 1750, 60)
        assertEquals(
            1830,
            restored.restore(listOf(repeated, current)) { mark, requested ->
                assertEquals(current, mark)
                assertEquals(line, requested)
                next
            },
        )
        assertEquals(925, restored.restore(listOf(current)))
        assertEquals(925, restored.restore(listOf(current)) { _, _ -> next.copy(block = 99) })
        assertNull(restored.restore(listOf(repeated)) { _, _ -> next })
    }

    @Test
    fun shorterLinesDoNotHideTheWordAtTheTopAndOldEntriesRemainReadable() {
        val old = ReadingLine(42, 300, 900, 50)
        val next = ReadingLine(42, 290, 300, 16)
        assertEquals(315, old.target(949, next))
        assertEquals(300, old.target(900, next))
        val mark = ReadingMark(ReadingRow("assistant", 13L, null, 0L), "body:2:first", 36, 1040, old)
        val prefs = InMemoryReadingPrefs()
        val store = ChatReadingPositionStore(prefs, "local")
        store.save("bot", "thread", ChatReadingPosition(listOf(mark), 985))
        val key = prefs.all.keys.single()
        val raw = org.json.JSONObject(prefs.getString(key, null)!!)
        raw.getJSONArray("marks").getJSONObject(0).put("line", org.json.JSONArray().put(-4))
        prefs.edit().putString(key, raw.toString()).apply()
        val fallback = requireNotNull(store.read("bot", "thread"))
        assertNull(fallback.candidates.single().line)
        assertEquals(969, fallback.restore(listOf(mark.copy(top = 20, line = null))))
    }

    @Test
    fun roundTripsContentAnchoredPositionAndRestoresWithFallbackAcrossColdRestart() {
        val prefs = InMemoryReadingPrefs()
        var clock = 1_000L
        val writer = ChatReadingPositionStore(prefs, accountKey = "https://dashboard.example", now = { ++clock })
        val firstRow = ReadingRow("assistant", server = 31L, admission = "adm-1", time = 120L, local = Any())
        val nextRow = ReadingRow("user", server = 32L, admission = null, time = 200L)
        val captured =
            requireNotNull(
                captureReadingPosition(
                    listOf(
                        ReadingMark(firstRow, null, 100, 600),
                        ReadingMark(firstRow, readingBodyKey(0, "第一段"), 100, 120),
                        ReadingMark(firstRow, readingBodyKey(1, "第二段重点"), 240, 440),
                        ReadingMark(nextRow, null, 720, 80),
                    ),
                    scroll = 280,
                    height = 480,
                ),
            )
        writer.save(profile = null, sessionId = "sess-1", position = captured)

        // Simulate cold restart with a new store instance reading from the same SharedPreferences
        val reader = ChatReadingPositionStore(prefs, accountKey = "https://dashboard.example/", now = { ++clock })
        val restored = requireNotNull(reader.read(profile = null, sessionId = "sess-1"))
        val shiftedLayout =
            listOf(
                ReadingMark(ReadingRow("assistant", server = 31L, admission = "adm-1", time = 120L), null, 180, 620),
                ReadingMark(
                    ReadingRow("assistant", server = 31L, admission = "adm-1", time = 120L),
                    readingBodyKey(1, "第二段重点"),
                    360,
                    440,
                ),
                ReadingMark(ReadingRow("user", server = 32L, admission = null, time = 200L), null, 840, 80),
            )
        // Exact body section restored (280 + 360 - 240 = 400)
        assertEquals(400, restored.restore(shiftedLayout))
        // If exact paragraph was collapsed/removed, falls back to row container (280 + 180 - 100 = 360)
        assertEquals(360, restored.restore(shiftedLayout.filter { it.part == null }))
        // If first row was removed, falls back to adjacent next row (280 + 840 - 720 = 400)
        assertEquals(400, restored.restore(listOf(shiftedLayout.last())))
        // If all anchors are absent, returns null safely
        assertNull(restored.restore(listOf(ReadingMark(ReadingRow("assistant", 999L, null, 999L), null, 50, 100))))
    }

    @Test
    fun enforcesBoundedLruCapAndRefreshesRecencyOnRead() {
        val prefs = InMemoryReadingPrefs()
        var clock = 100L
        val store = ChatReadingPositionStore(prefs, accountKey = "https://dashboard.example", maxEntries = 3, now = { ++clock })

        fun pos(id: Long) = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", id, null, id), null, 100, 200)), 150)

        store.save(null, "s1", pos(1))
        store.save(null, "s2", pos(2))
        store.save(null, "s3", pos(3))
        // Touch s1 so s2 becomes the least recently used entry
        assertNotNull(store.read(null, "s1"))
        store.save(null, "s4", pos(4))

        assertNotNull(store.read(null, "s1"))
        assertNull(store.read(null, "s2"))
        assertNotNull(store.read(null, "s3"))
        assertNotNull(store.read(null, "s4"))
    }

    @Test
    fun isolatesPortalsAndPreservesAuthorizedPositionsAcrossSignOutAndReopen() {
        val prefs = InMemoryReadingPrefs()
        val portalA = ChatReadingPositionStore(prefs, accountKey = "https://a.example")
        val portalB = ChatReadingPositionStore(prefs, accountKey = "https://b.example")
        val sample = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 10L, null, 10L), null, 100, 100)), 120)

        portalA.save(null, "shared-id", sample)
        portalA.save("review", "shared-id", sample)
        portalA.save("coder", "shared-id", sample)
        portalB.save(null, "shared-id", sample)

        // Revoking "coder" keeps default + "review" and does not touch portalB
        portalA.retainProfiles(allowedProfiles = setOf("default", "review"), defaultProfile = "default")
        assertNotNull(portalA.read(null, "shared-id"))
        assertNotNull(portalA.read("review", "shared-id"))
        assertNull(portalA.read("coder", "shared-id"))
        assertNotNull(portalB.read(null, "shared-id"))

        // Removing stale session or saving null removes only that entry
        portalA.save("review", "shared-id", null)
        assertNull(portalA.read("review", "shared-id"))
        assertNotNull(portalA.read(null, "shared-id"))

        val reopened = ChatReadingPositionStore(prefs, accountKey = "https://a.example")
        assertEquals(sample, reopened.peek(null, "shared-id"))
        assertNotNull(portalB.read(null, "shared-id"))
    }

    @Test
    fun dropsTransientOnlyMarksAndRecoversSafelyFromCorruptEntries() {
        val prefs = InMemoryReadingPrefs()
        val store = ChatReadingPositionStore(prefs, accountKey = "https://dashboard.example")
        val transient = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", null, null, 0L, local = Any()), null, 0, 50)), 40)
        store.save(null, "s-local", transient)
        assertNull(store.read(null, "s-local"))

        // Corrupt JSON in preferences must return null without throwing
        prefs.edit().putString("pos:25:https://dashboard.example|0::corrupt", "{bad-json").apply()
        assertNull(store.read(null, "corrupt"))
    }

    @Test
    fun peekAndPeekAnyDoNotClobberLruOrderDuringColdStartBulkHydration() {
        val prefs = InMemoryReadingPrefs()
        var clock = 100L
        val store = ChatReadingPositionStore(prefs, accountKey = "https://dashboard.example", maxEntries = 2, now = { clock })
        val pos1 = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 1L, null, 1L), null, 0, 80)), 100)
        val pos2 = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 2L, null, 2L), null, 0, 80)), 200)
        val pos3 = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 3L, null, 3L), null, 0, 80)), 300)
        val pos4 = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 4L, null, 4L), null, 0, 80)), 400)

        store.save("default", "s1", pos1)
        clock = 200L
        store.save("default", "s2", pos2)

        // Bulk hydration via peek/peekAny must NOT refresh s1's LRU timestamp
        clock = 300L
        assertEquals(pos1, store.peek("default", "s1"))
        assertEquals(pos1, store.peekAny("default", null, "s1"))

        clock = 400L
        store.save("default", "s3", pos3)
        assertNull("s1 must still be evicted because peek did not touch LRU order", store.peek("default", "s1"))
        assertEquals(pos2, store.peek("default", "s2"))
        assertEquals(pos3, store.peek("default", "s3"))

        // Explicit read DOES touch s2 so s3 becomes the LRU victim
        clock = 500L
        assertEquals(pos2, store.read("default", "s2"))
        clock = 600L
        store.save("default", "s4", pos4)
        assertEquals(pos2, store.peek("default", "s2"))
        assertNull(store.peek("default", "s3"))
        assertEquals(pos4, store.peek("default", "s4"))
    }

    @Test
    fun fastTimestampExtractorIgnoresNestedKeysAndStaysCoherentAcrossSharedPrefs() {
        assertEquals(123456L, extractReadingPositionTimestamp("""{"at":123456,"scroll":10,"marks":[]}"""))
        assertEquals(789L, extractReadingPositionTimestamp("""{"marks":[{"part":"{\"at\":999,}","at":11}],"at":789,"scroll":0}"""))
        assertEquals(42L, extractReadingPositionTimestamp("""{"at":42,"nested":{"x":[true,false,null,-1.5e2,"a\"b"]}}"""))
        assertNull(extractReadingPositionTimestamp("""{"marks":[{"at":11}],"scroll":0}"""))
        assertNull(extractReadingPositionTimestamp("""{"at":123, "bad": }"""))
        assertNull(extractReadingPositionTimestamp("""{"at":100,"at":200}"""))
        assertNull(extractReadingPositionTimestamp("""{"at":123} trailing"""))
        assertNull(extractReadingPositionTimestamp("""{"at":123,}"""))
        assertNull(extractReadingPositionTimestamp("""{bad-json"""))

        val prefs = InMemoryReadingPrefs()
        var clock = 10L
        val writerA = ChatReadingPositionStore(prefs, "acct", maxEntries = 2, now = { ++clock })
        val writerB = ChatReadingPositionStore(prefs, "acct", maxEntries = 2, now = { ++clock })

        fun pos(id: Long) = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", id, null, id), null, 0, 80)), 100)

        writerA.save("default", "s1", pos(1))
        writerA.save("default", "s2", pos(2))
        // writerB updates s1 externally; writerA must observe the newer timestamp and evict s2.
        writerB.save("default", "s1", pos(1))
        writerA.save("default", "s3", pos(3))
        assertNotNull(writerA.peek("default", "s1"))
        assertNull(writerA.peek("default", "s2"))
        assertNotNull(writerA.peek("default", "s3"))
    }

    @Test
    fun sessionHelpersEnforceGuardConditionsAndTouchOnlyWhenRequested() {
        val prefs = InMemoryReadingPrefs()
        var clock = 100L
        val store = ChatReadingPositionStore(prefs, "acct", maxEntries = 2, now = { clock })
        val pos1 = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 1L, null, 1L), null, 0, 80)), 100)
        val pos2 = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 2L, null, 2L), null, 0, 80)), 200)
        val pos3 = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 3L, null, 3L), null, 0, 80)), 300)

        val session =
            SessionState("s-1").apply {
                botProfile = "alpha"
                storedSessionId = "stored-1"
                sessionId = "sid-1"
                readingPosition = pos1
            }
        assertEquals("stored-1", stableReadingSessionId(session) { false })
        assertNull(stableReadingSessionId(session) { true })
        assertNull(stableReadingSessionId(SessionState("blank").apply { storedSessionId = "" }) { false })
        assertNull(
            stableReadingSessionId(
                SessionState("room").apply {
                    hostedRoomKey = "group:room"
                    storedSessionId = "r-1"
                },
            ) { false },
        )
        assertNull(
            stableReadingSessionId(
                SessionState("stale").apply {
                    stale = true
                    storedSessionId = "st-1"
                },
            ) { false },
        )
        assertNull(
            stableReadingSessionId(
                SessionState("ph").apply {
                    placeholderSid = true
                    storedSessionId = "ph-1"
                },
            ) { false },
        )

        // Blocked saves do nothing (logged out, denied profile, or untouched session).
        store.saveSessionNow(session, logged = false, canDisplayProfile = { true }, crossesForkBoundary = { false })
        store.saveSessionNow(session, logged = true, canDisplayProfile = { false }, crossesForkBoundary = { false })
        val untouched =
            SessionState("u-1").apply {
                botProfile = "alpha"
                storedSessionId = "stored-u"
            }
        store.saveSessionNow(untouched, logged = true, canDisplayProfile = { true }, crossesForkBoundary = { false })
        assertNull(store.peek("alpha", "stored-1"))
        assertNull(store.peek("alpha", "stored-u"))

        // Allowed save persists under storedSessionId.
        store.saveSessionNow(session, logged = true, canDisplayProfile = { true }, crossesForkBoundary = { false })
        clock = 200L
        store.save("alpha", "stored-2", pos2)

        // Hydrate with touch = false restores position without refreshing LRU order.
        clock = 300L
        session.readingPosition = null
        store.hydrateSession(
            session = session,
            logged = false,
            canDisplayProfile = { true },
            crossesForkBoundary = { false },
            touch = false,
        )
        assertNull(session.readingPosition)
        store.hydrateSession(
            session = session,
            logged = true,
            canDisplayProfile = { true },
            crossesForkBoundary = { false },
            touch = false,
        )
        assertEquals(pos1, session.readingPosition)
        // Explicit touchSession refreshes stored-1 so stored-2 gets evicted instead.
        clock = 400L
        store.touchSession(session, logged = true, canDisplayProfile = { true }, crossesForkBoundary = { false })
        clock = 500L
        store.save("alpha", "stored-3", pos3)
        assertEquals(pos1, store.peek("alpha", "stored-1"))
        assertNull(store.peek("alpha", "stored-2"))
        assertEquals(pos3, store.peek("alpha", "stored-3"))

        // Clearing a previously set readingPosition bumps readingPositionRevision so saveSessionNow removes it.
        session.readingPosition = null
        store.saveSessionNow(session, logged = true, canDisplayProfile = { true }, crossesForkBoundary = { false })
        assertNull(store.peek("alpha", "stored-1"))
    }

    internal class InMemoryReadingPrefs(
        private val committed: () -> Boolean = { true },
    ) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = data[key] as? String ?: defValue

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = (data[key] as? Set<*>)?.map { it as String }?.toMutableSet() ?: defValues

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = data[key] as? Int ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = data[key] as? Long ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = data[key] as? Float ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = data[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = key in data

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private val removed = HashSet<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            if (value == null) removed.add(key) else pending[key] = value
                        }
                    }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            if (values == null) removed.add(key) else pending[key] = values.toSet()
                        }
                    }

                override fun putInt(
                    key: String?,
                    value: Int,
                ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

                override fun remove(key: String?): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            pending.remove(key)
                            removed.add(key)
                        }
                    }

                override fun clear(): SharedPreferences.Editor =
                    apply {
                        cleared = true
                        pending.clear()
                        removed.clear()
                    }

                override fun commit(): Boolean {
                    if (cleared) data.clear()
                    removed.forEach(data::remove)
                    data.putAll(pending)
                    return committed()
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
