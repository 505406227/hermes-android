package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreferenceChangesAndAvatarRecoveryTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private class InMemorySharedPrefs(
        private val mutateMemoryOnFailedCommit: Boolean = true,
    ) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        var failCommit = false
        var onCommit: (() -> Unit)? = null
        var editCount = 0

        fun seedRaw(
            key: String,
            value: Any?,
        ) {
            data[key] = value
        }

        fun rawValue(key: String): Any? = data[key]

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? {
            if (key == null || !data.containsKey(key)) return defValue
            val value = data[key] ?: return defValue
            if (value !is String) throw ClassCastException("Expected String for $key, got ${value::class.java.name}")
            return value
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? {
            if (key == null || !data.containsKey(key)) return defValues
            val value = data[key] ?: return defValues
            if (value !is Set<*>) throw ClassCastException("Expected Set for $key, got ${value::class.java.name}")
            return value as MutableSet<String>
        }

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int {
            if (key == null || !data.containsKey(key)) return defValue
            val value = data[key] ?: return defValue
            if (value !is Int) throw ClassCastException("Expected Int for $key, got ${value::class.java.name}")
            return value
        }

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long {
            if (key == null || !data.containsKey(key)) return defValue
            val value = data[key] ?: return defValue
            if (value !is Long) throw ClassCastException("Expected Long for $key, got ${value::class.java.name}")
            return value
        }

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float {
            if (key == null || !data.containsKey(key)) return defValue
            val value = data[key] ?: return defValue
            if (value !is Float) throw ClassCastException("Expected Float for $key, got ${value::class.java.name}")
            return value
        }

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean {
            if (key == null || !data.containsKey(key)) return defValue
            val value = data[key] ?: return defValue
            if (value !is Boolean) throw ClassCastException("Expected Boolean for $key, got ${value::class.java.name}")
            return value
        }

        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)

        override fun edit(): SharedPreferences.Editor {
            editCount++
            return object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private val removed = HashSet<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            if (value == null) {
                                pending.remove(key)
                                removed.add(key)
                            } else {
                                removed.remove(key)
                                pending[key] = value
                            }
                        }
                    }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            if (values == null) {
                                pending.remove(key)
                                removed.add(key)
                            } else {
                                removed.remove(key)
                                // Deliberately keep the caller-supplied Set reference to verify PreferenceChanges clones defensively.
                                pending[key] = values
                            }
                        }
                    }

                override fun putInt(
                    key: String?,
                    value: Int,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            removed.remove(key)
                            pending[key] = value
                        }
                    }

                override fun putLong(
                    key: String?,
                    value: Long,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            removed.remove(key)
                            pending[key] = value
                        }
                    }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            removed.remove(key)
                            pending[key] = value
                        }
                    }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            removed.remove(key)
                            pending[key] = value
                        }
                    }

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

                private fun flush() {
                    if (cleared) data.clear()
                    removed.forEach(data::remove)
                    data.putAll(pending)
                }

                override fun commit(): Boolean {
                    onCommit?.invoke()
                    val shouldFail = failCommit
                    if (!shouldFail || mutateMemoryOnFailedCommit) {
                        flush()
                    }
                    return !shouldFail
                }

                override fun apply() {
                    flush()
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test
    fun revocationRetriesOnlyOrdinaryFailuresWithANewRevision() {
        for (failure in listOf(java.util.concurrent.CancellationException(), AssertionError())) {
            val prefs = InMemorySharedPrefs().apply { onCommit = { throw failure } }
            assertTrue(failure === assertThrows(failure.javaClass) { prefs.commitRevocation { remove("key") } })
            assertEquals(1, prefs.editCount)
        }
        val prefs = InMemorySharedPrefs()
        prefs.onCommit = {
            prefs.onCommit = null
            throw IllegalStateException()
        }
        assertTrue(prefs.commitRevocation { remove("key") })
        assertEquals(2, prefs.editCount)
        assertTrue(prefs.contains("delivery-revision"))
    }

    @Test
    fun interruptedWriteOrRollbackStillRestoresEarlierFilesBeforePropagating() {
        for (failure in listOf(java.util.concurrent.CancellationException(), AssertionError())) {
            for (interrupted in 1..2) {
                val first = InMemorySharedPrefs().apply { seedRaw("key", "before") }
                var attempts = 0
                val last =
                    ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                        if (++attempts == interrupted) throw failure
                        false
                    }
                var published = false
                val changes = PreferenceChanges()
                changes.stage(first, mapOf("key" to "after")) { published = true }
                changes.stage(last, mapOf("key" to "added"))
                assertTrue(failure === assertThrows(failure.javaClass) { changes.save() })
                assertEquals("before", first.getString("key", null))
                assertFalse(last.contains("key"))
                assertFalse(published)
            }
        }
    }

    @Test
    fun stageAndCommitSupportsFloatAndDefensivelyClonesStringSets() {
        val prefs = InMemorySharedPrefs()
        prefs.seedRaw("obsolete", "drop")
        val mutableTags = linkedSetOf("alpha", "beta")
        val stagedFields =
            linkedMapOf<String, Any?>(
                "ratio" to 1.75f,
                "tags" to mutableTags,
                "obsolete" to null,
                "flag" to true,
                "count" to 3,
                "stamp" to 42L,
                "label" to "ok",
            )
        var published = false
        val changes = PreferenceChanges()
        changes.stage(prefs, stagedFields) { published = true }

        // Mutate both the original map and the original set before save() runs.
        mutableTags.add("mutated-before-save")
        stagedFields["ratio"] = 99.0f

        assertTrue(changes.save())
        assertTrue(published)
        assertEquals(1.75f, prefs.getFloat("ratio", 0f), 0f)
        assertEquals(setOf("alpha", "beta"), prefs.getStringSet("tags", null))
        assertEquals(listOf("alpha", "beta"), prefs.getStringSet("tags", null)?.toList())
        assertFalse(prefs.contains("obsolete"))
        assertEquals(true, prefs.getBoolean("flag", false))
        assertEquals(3, prefs.getInt("count", 0))
        assertEquals(42L, prefs.getLong("stamp", 0L))
        assertEquals("ok", prefs.getString("label", null))

        // Direct commitOrRestore must also clone defensively against post-commit caller mutation.
        val directSet = linkedSetOf("one", "two")
        assertTrue(prefs.commitOrRestore(mapOf("direct" to directSet, "scale" to 2.5f)))
        directSet.add("mutated-after-commit")
        assertEquals(setOf("one", "two"), prefs.getStringSet("direct", null))
        assertEquals(2.5f, prefs.getFloat("scale", 0f), 0f)

        // Reject sets containing non-String elements (including null) without modifying existing keys.
        assertFalse(prefs.commitOrRestore(mapOf("label" to "changed", "bad" to setOf("ok", 123))))
        assertEquals("ok", prefs.getString("label", null))
        assertFalse(prefs.contains("bad"))
        assertFalse(prefs.commitOrRestore(mapOf("label" to "changed-again", "bad_null" to setOf("ok", null))))
        assertEquals("ok", prefs.getString("label", null))
        assertFalse(prefs.contains("bad_null"))
    }

    @Test
    fun multiFileRollbackRestoresAllSupportedTypesAndClonedPriorSetAndRemovesAddedKeys() {
        val file1 = InMemorySharedPrefs(mutateMemoryOnFailedCommit = true)
        val file2 = InMemorySharedPrefs(mutateMemoryOnFailedCommit = true)
        val priorSet = linkedSetOf("x", "y")
        file1.seedRaw("s", "orig")
        file1.seedRaw("i", 7)
        file1.seedRaw("l", 99L)
        file1.seedRaw("b", true)
        file1.seedRaw("f", 1.25f)
        file1.seedRaw("tags", priorSet)
        file2.seedRaw("f2_s", "keep")
        file2.failCommit = true
        // Mutate the live Set originally returned by file1.all right before file2's commit fails.
        file2.onCommit = { priorSet.add("mutated-before-rollback") }

        var publishedCount = 0
        val changes = PreferenceChanges()
        changes.stage(
            file1,
            mapOf(
                "s" to "new",
                "i" to 8,
                "l" to 100L,
                "b" to false,
                "f" to 9.75f,
                "tags" to linkedSetOf("z"),
                "added" to "temporary",
            ),
        ) { publishedCount++ }
        changes.stage(file2, mapOf("f2_s" to "bad")) { publishedCount++ }

        assertFalse(changes.save())
        assertEquals(0, publishedCount)
        assertEquals("orig", file1.getString("s", null))
        assertEquals(7, file1.getInt("i", 0))
        assertEquals(99L, file1.getLong("l", 0L))
        assertEquals(true, file1.getBoolean("b", false))
        assertEquals(1.25f, file1.getFloat("f", 0f), 0f)
        assertEquals(listOf("x", "y"), file1.getStringSet("tags", null)?.toList())
        assertFalse(file1.contains("added"))
        assertEquals("keep", file2.getString("f2_s", null))
    }

    @Test
    fun healingOverwriteOfUnrepresentablePriorValueSucceedsAndRollbackOmitsItSafely() {
        val healing = InMemorySharedPrefs()
        healing.seedRaw("corrupt_obj", Any())
        healing.seedRaw("corrupt_set", linkedSetOf("ok", 123))
        healing.seedRaw("valid", "before")

        assertTrue(
            healing.commitOrRestore(
                mapOf(
                    "corrupt_obj" to "healed",
                    "corrupt_set" to setOf("clean"),
                    "valid" to "after",
                ),
            ),
        )
        assertEquals("healed", healing.getString("corrupt_obj", null))
        assertEquals(setOf("clean"), healing.getStringSet("corrupt_set", null))
        assertEquals("after", healing.getString("valid", null))

        // When file 2 fails after file 1 overwrote unrepresentable keys, valid keys roll back cleanly
        // and unrepresentable keys are omitted from rollback (never re-corrupted, never throwing).
        val file1 = InMemorySharedPrefs(mutateMemoryOnFailedCommit = true)
        val file2 = InMemorySharedPrefs(mutateMemoryOnFailedCommit = true)
        val unexpectedObj = Any()
        val unexpectedSet = linkedSetOf<Any?>("bad", 99)
        file1.seedRaw("corrupt_obj", unexpectedObj)
        file1.seedRaw("corrupt_set", unexpectedSet)
        file1.seedRaw("f", 3.5f)
        file1.seedRaw("tags", linkedSetOf("t1"))
        file1.seedRaw("s", "old")
        file2.seedRaw("other", "orig")
        file2.failCommit = true

        val changes = PreferenceChanges()
        changes.stage(
            file1,
            mapOf(
                "corrupt_obj" to "healed_obj",
                "corrupt_set" to setOf("healed_set"),
                "f" to 8.5f,
                "tags" to setOf("t2"),
                "s" to "new",
                "added" to true,
            ),
        )
        changes.stage(file2, mapOf("other" to "changed"))

        assertFalse(changes.save())
        assertEquals(3.5f, file1.getFloat("f", 0f), 0f)
        assertEquals(setOf("t1"), file1.getStringSet("tags", null))
        assertEquals("old", file1.getString("s", null))
        assertFalse(file1.contains("added"))
        assertEquals("healed_obj", file1.rawValue("corrupt_obj"))
        assertEquals(setOf("healed_set"), file1.rawValue("corrupt_set"))
        assertEquals("orig", file2.getString("other", null))

        // When only an unrepresentable key was staged on file 1, rollback performs no redundant empty commit.
        val onlyCorrupt = InMemorySharedPrefs(mutateMemoryOnFailedCommit = true)
        val failingPeer = InMemorySharedPrefs(mutateMemoryOnFailedCommit = true).apply { failCommit = true }
        onlyCorrupt.seedRaw("only", Any())
        val onlyChanges = PreferenceChanges()
        onlyChanges.stage(onlyCorrupt, mapOf("only" to "clean"))
        onlyChanges.stage(failingPeer, mapOf("k" to "v"))
        assertFalse(onlyChanges.save())
        assertEquals(1, onlyCorrupt.editCount)
        assertEquals("clean", onlyCorrupt.getString("only", null))
    }

    @Test
    fun botAvatarBookSurvivesWrongTypedEntriesRollsBackOnFailureAndHealsCleanly() =
        runBlocking {
            val dir = temporary.newFolder()
            val prefs = InMemorySharedPrefs(mutateMemoryOnFailedCommit = true)
            val setupBook = BotAvatarBook(prefs, dir)
            setupBook.update("healthy") { old ->
                old.copy(still = create("png").apply { writeText("healthy") }.name, playback = AvatarPlayback.Always)
            }
            val healthyChoice = setupBook.choice("healthy")

            val wrongEntries =
                listOf(
                    "int" to 42,
                    "bool" to true,
                    "float" to 1.5f,
                    "set" to linkedSetOf("not", "json"),
                )
            for ((profile, wrongValue) in wrongEntries) {
                prefs.seedRaw("gallery.$profile", wrongValue)
            }
            val book = BotAvatarBook(prefs, dir)
            val expectedFiles = healthyChoice.files.toMutableSet()

            for ((profile, wrongValue) in wrongEntries) {
                assertEquals(AvatarSettings(), book.choice(profile))
                assertEquals(healthyChoice, book.choice("healthy"))

                // Failed commit must roll back the wrong-typed entry cleanly and leave healthy sibling untouched.
                prefs.failCommit = true
                val failed =
                    runCatching {
                        book.update(profile) { old ->
                            old.copy(still = create("png").apply { writeText("pending-$profile") }.name)
                        }
                    }
                assertTrue("Expected failure for $profile", failed.isFailure)
                assertEquals(AvatarSettings(), book.choice(profile))
                assertEquals(healthyChoice, book.choice("healthy"))
                assertEquals(wrongValue, prefs.rawValue("gallery.$profile"))
                assertEquals(wrongValue::class, prefs.rawValue("gallery.$profile")!!::class)
                assertEquals(expectedFiles, dir.list().orEmpty().toSet())

                // Once writes succeed, healing replaces the wrong-typed entry with a valid encoded AvatarSettings string.
                prefs.failCommit = false
                book.update(profile) { old ->
                    old.copy(still = create("png").apply { writeText("healed-$profile") }.name, playback = AvatarPlayback.Static)
                }
                val healed = book.choice(profile)
                assertTrue(prefs.rawValue("gallery.$profile") is String)
                expectedFiles += healed.files
                assertEquals(healed, BotAvatarBook(prefs, dir).choice(profile))
                assertEquals(healthyChoice, BotAvatarBook(prefs, dir).choice("healthy"))
                assertEquals(expectedFiles, dir.list().orEmpty().toSet())
            }

            // Clearing a wrong-typed entry rolls back on failure and removes the key when writable.
            val clearWrongSet = linkedSetOf("stale")
            prefs.seedRaw("gallery.clearme", clearWrongSet)
            val clearBook = BotAvatarBook(prefs, dir)
            prefs.failCommit = true
            val clearFailed = runCatching { clearBook.update("clearme") { AvatarSettings() } }
            assertTrue(clearFailed.isFailure)
            assertEquals(setOf("stale"), prefs.rawValue("gallery.clearme"))
            prefs.failCommit = false
            clearBook.update("clearme") { AvatarSettings() }
            assertFalse(prefs.contains("gallery.clearme"))
            assertEquals(healthyChoice, BotAvatarBook(prefs, dir).choice("healthy"))

            // Arbitrary unrepresentable object at gallery.obj also heals cleanly without throwing.
            prefs.seedRaw("gallery.obj", Any())
            val objBook = BotAvatarBook(prefs, dir)
            objBook.update("obj") { old ->
                old.copy(still = create("png").apply { writeText("obj-healed") }.name)
            }
            val healedObj = objBook.choice("obj")
            expectedFiles += healedObj.files
            assertEquals(healedObj, BotAvatarBook(prefs, dir).choice("obj"))
            assertEquals(expectedFiles, dir.list().orEmpty().toSet())
        }
}
