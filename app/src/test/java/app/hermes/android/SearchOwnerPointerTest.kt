package app.hermes.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class SearchOwnerPointerTest {
    private class FakeSearchPrefs(
        initial: Map<String, Any?> = emptyMap(),
    ) : SharedPreferences {
        // Mirrors Android SharedPreferencesImpl: mMap (data) mutates before disk write succeeds or fails.
        val data = linkedMapOf<String, Any?>()
        val diskSnapshot = linkedMapOf<String, Any?>()
        var commitCount = 0
        var failNextCommit = false

        init {
            copyMap(initial, data)
            copyMap(initial, diskSnapshot)
        }

        fun seedCommitted(
            key: String,
            value: Any?,
        ) {
            val copied = copyValue(value)
            data[key] = copied
            diskSnapshot[key] = copyValue(copied)
        }

        fun reopenFromDisk(): FakeSearchPrefs = FakeSearchPrefs(diskSnapshot)

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = data[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = (data[key] as? Set<String>)?.toMutableSet() ?: defValues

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
                private val pending = linkedMapOf<String, Any?>()
                private val removals = linkedSetOf<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply {
                    if (key != null) {
                        removals -= key
                        pending[key] = value
                    }
                }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = apply {
                    if (key != null) {
                        removals -= key
                        pending[key] = values?.toSet()
                    }
                }

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply {
                    if (key != null) {
                        removals -= key
                        pending[key] = value
                    }
                }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply {
                    if (key != null) {
                        removals -= key
                        pending[key] = value
                    }
                }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply {
                    if (key != null) {
                        removals -= key
                        pending[key] = value
                    }
                }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply {
                    if (key != null) {
                        removals -= key
                        pending[key] = value
                    }
                }

                override fun remove(key: String?) =
                    apply {
                        if (key != null) {
                            pending.remove(key)
                            removals += key
                        }
                    }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    commitCount++
                    if (cleared) data.clear()
                    removals.forEach(data::remove)
                    pending.forEach { (key, value) -> data[key] = copyValue(value) }
                    if (failNextCommit) {
                        failNextCommit = false
                        return false
                    }
                    copyMap(data, diskSnapshot)
                    return true
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private companion object {
            fun copyValue(value: Any?): Any? = if (value is Set<*>) value.toSet() else value

            fun copyMap(
                source: Map<String, Any?>,
                target: MutableMap<String, Any?>,
            ) {
                target.clear()
                source.forEach { (key, value) -> target[key] = copyValue(value) }
            }
        }
    }

    private fun sequenceGenerator(vararg ids: String): () -> String {
        val iterator = ids.iterator()
        return { if (iterator.hasNext()) iterator.next() else UUID.randomUUID().toString() }
    }

    @Test
    fun freshInstallDefersCommitAndSharesPendingOwnerAcrossHandles() {
        val prefs = FakeSearchPrefs()
        var revisions = 0
        val pointer = SearchOwnerPointer(prefs, Any(), onRevisionBump = { revisions++ })

        val (owner1, persisted1) = pointer.acquire()
        val (owner2, persisted2) = pointer.acquire()
        assertEquals(owner1, owner2)
        assertFalse(persisted1)
        assertFalse(persisted2)
        assertEquals(0, prefs.commitCount)
        assertNull(prefs.getString(KEY_OWNER, null))
        assertNull(prefs.diskSnapshot[KEY_OWNER])

        assertTrue(pointer.ensurePersisted(owner1))
        assertEquals(1, prefs.commitCount)
        assertEquals(owner1, prefs.getString(KEY_OWNER, null))
        assertEquals(owner1, prefs.diskSnapshot[KEY_OWNER])

        assertTrue(pointer.ensurePersisted(owner2))
        assertEquals(1, prefs.commitCount)
        assertEquals(0, revisions)
    }

    @Test
    fun existingValidOwnerIsReturnedWithoutCommitAndCorruptValueGeneratesFreshDeferredOwner() {
        val prefs = FakeSearchPrefs()
        val existing = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, existing)
        val pointer = SearchOwnerPointer(prefs, Any(), onRevisionBump = {})

        val (acquired, persisted) = pointer.acquire()
        assertEquals(existing, acquired)
        assertTrue(persisted)
        assertEquals(0, prefs.commitCount)

        prefs.seedCommitted(KEY_OWNER, "not-a-uuid")
        val (fresh, freshPersisted) = pointer.acquire()
        assertNotEquals(existing, fresh)
        assertFalse(freshPersisted)
        assertEquals(0, prefs.commitCount)
        assertTrue(pointer.ensurePersisted(fresh))
        assertEquals(1, prefs.commitCount)
        assertEquals(fresh, prefs.getString(KEY_OWNER, null))
        assertEquals(fresh, prefs.diskSnapshot[KEY_OWNER])
    }

    @Test
    fun externalOwnerSwapBeforeFirstPersistFailsClosedWithoutOverwriting() {
        val prefs = FakeSearchPrefs()
        val pointer = SearchOwnerPointer(prefs, Any(), onRevisionBump = {})
        val (pending, persisted) = pointer.acquire()
        assertFalse(persisted)

        val external = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, external)

        assertFalse(pointer.ensurePersisted(pending))
        assertEquals(0, prefs.commitCount)
        assertEquals(external, prefs.getString(KEY_OWNER, null))
        assertEquals(external, prefs.diskSnapshot[KEY_OWNER])
    }

    @Test
    fun commitFailureFailsClosedAndSubsequentHandleCanRecover() {
        val prefs = FakeSearchPrefs()
        var revisions = 0
        val pointer = SearchOwnerPointer(prefs, Any(), onRevisionBump = { revisions++ })
        val (failedOwner, _) = pointer.acquire()

        prefs.failNextCommit = true
        assertFalse(pointer.ensurePersisted(failedOwner))
        assertEquals(1, prefs.commitCount)
        assertEquals(1, revisions)
        // Android SharedPreferencesImpl leaves the failed write visible in memory even though disk is unchanged.
        assertEquals(failedOwner, prefs.getString(KEY_OWNER, null))
        assertNull(prefs.diskSnapshot[KEY_OWNER])

        // Same unpersisted handle remains closed without trusting in-memory prefs or spamming commits.
        assertFalse(pointer.ensurePersisted(failedOwner))
        assertEquals(1, prefs.commitCount)

        // New handle via the same pointer ignores the failed in-memory UUID and starts fresh.
        val (recovered, recoveredPersisted) = pointer.acquire()
        assertNotEquals(failedOwner, recovered)
        assertFalse(recoveredPersisted)
        assertTrue(pointer.ensurePersisted(recovered))
        assertEquals(2, prefs.commitCount)
        assertEquals(recovered, prefs.getString(KEY_OWNER, null))
        assertEquals(recovered, prefs.diskSnapshot[KEY_OWNER])
        assertFalse(pointer.ensurePersisted(failedOwner))

        val reopened = SearchOwnerPointer(prefs.reopenFromDisk(), Any(), onRevisionBump = {})
        assertEquals(recovered to true, reopened.acquire())
    }

    @Test
    fun failedFirstWriteReopenFromDiskStartsCleanAndDocumentsSameProcessBoundary() {
        val prefs = FakeSearchPrefs()
        val failedOwner = UUID.randomUUID().toString()
        val restartedOwner = UUID.randomUUID().toString()
        val secondFailedOwner = UUID.randomUUID().toString()
        var revisions = 0
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = Any(),
                onRevisionBump = { revisions++ },
                generateOwner = sequenceGenerator(failedOwner, secondFailedOwner, restartedOwner),
            )
        val (initial, _) = pointer.acquire()
        assertEquals(failedOwner, initial)

        prefs.failNextCommit = true
        assertFalse(pointer.ensurePersisted(initial))
        assertEquals(failedOwner, prefs.getString(KEY_OWNER, null))
        assertNull(prefs.diskSnapshot[KEY_OWNER])

        // Simulate process restart: disk snapshot does not contain the failed in-memory UUID.
        val restarted = SearchOwnerPointer(prefs.reopenFromDisk(), Any(), onRevisionBump = {})
        val (afterRestart, afterRestartPersisted) = restarted.acquire()
        assertNotEquals(failedOwner, afterRestart)
        assertFalse(afterRestartPersisted)

        // Document same-process limitation: a separate SearchOwnerPointer bypassing LocalSessionSearchStorage's
        // shared pointer cannot detect an uncommitted SharedPreferencesImpl mMap entry.
        val separateOverSamePrefs = SearchOwnerPointer(prefs, Any(), onRevisionBump = {})
        assertEquals(failedOwner to true, separateOverSamePrefs.acquire())

        // Consecutive failures on the original pointer continue failing closed until a commit succeeds.
        val (retry, retryPersisted) = pointer.acquire()
        assertEquals(secondFailedOwner, retry)
        assertFalse(retryPersisted)
        prefs.failNextCommit = true
        assertFalse(pointer.ensurePersisted(retry))
        assertFalse(pointer.ensurePersisted(retry))
        assertFalse(pointer.ensurePersisted(failedOwner))
        assertEquals(2, revisions)

        val (finalOwner, finalPersisted) = pointer.acquire()
        assertEquals(restartedOwner, finalOwner)
        assertFalse(finalPersisted)
        assertTrue(pointer.ensurePersisted(finalOwner))
        assertEquals(restartedOwner, prefs.diskSnapshot[KEY_OWNER])
        assertFalse(pointer.ensurePersisted(retry))
    }

    @Test
    fun clearWorksBothBeforeFirstPersistAndAfterOwnerIsPersisted() {
        val prefs = FakeSearchPrefs()
        var revisions = 0
        val pointer = SearchOwnerPointer(prefs, Any(), onRevisionBump = { revisions++ })

        // Clearing an unpersisted owner rotates once without adding a never-opened UUID to cleared_owners.
        val (pending, _) = pointer.acquire()
        assertTrue(pointer.clear(pending))
        assertEquals(1, prefs.commitCount)
        assertEquals(1, revisions)
        val rotated = requireNotNull(prefs.getString(KEY_OWNER, null))
        assertNotEquals(pending, rotated)
        assertEquals(rotated, prefs.diskSnapshot[KEY_OWNER])
        assertFalse(pointer.ensurePersisted(pending))
        assertNull(prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertNull(prefs.diskSnapshot[KEY_CLEARED_OWNERS])

        // Clearing a persisted owner records it in cleared_owners and rotates to a new UUID.
        assertTrue(pointer.clear(rotated))
        assertEquals(2, prefs.commitCount)
        assertEquals(2, revisions)
        val next = requireNotNull(prefs.getString(KEY_OWNER, null))
        assertNotEquals(rotated, next)
        assertEquals(next, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(rotated), prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertEquals(setOf(rotated), prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertFalse(pointer.ensurePersisted(rotated))
    }

    @Test
    fun failedClearOfPersistedOwnerNeverTrustsNextOwnerAndRecoversOnRetry() {
        val prefs = FakeSearchPrefs()
        val ownerA = UUID.randomUUID().toString()
        val preRetired = UUID.randomUUID().toString()
        val failedNext = UUID.randomUUID().toString()
        val retryNext = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, ownerA)
        prefs.seedCommitted(KEY_CLEARED_OWNERS, setOf(preRetired))
        var revisions = 0
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = Any(),
                onRevisionBump = { revisions++ },
                generateOwner = sequenceGenerator(failedNext, retryNext),
            )

        prefs.failNextCommit = true
        assertFalse(pointer.clear(ownerA))
        assertEquals(1, prefs.commitCount)
        assertEquals(1, revisions)
        assertEquals(failedNext, prefs.getString(KEY_OWNER, null))
        assertEquals(setOf(preRetired, ownerA), prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertEquals(ownerA, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(preRetired), prefs.diskSnapshot[KEY_CLEARED_OWNERS])

        // Neither the failed nextOwner nor the old ownerA handle may be treated as active on this pointer.
        assertFalse(pointer.ensurePersisted(failedNext))
        assertFalse(pointer.ensurePersisted(ownerA))

        // Process restart reloads the untouched durable owner and cleared_owners set.
        val restartedPrefs = prefs.reopenFromDisk()
        val restarted = SearchOwnerPointer(restartedPrefs, Any(), onRevisionBump = {})
        assertEquals(ownerA to true, restarted.acquire())
        assertEquals(setOf(preRetired), restartedPrefs.getStringSet(KEY_CLEARED_OWNERS, null))

        // Retrying clear(ownerA) succeeds and commits both ownerA and preRetired to disk.
        assertTrue(pointer.clear(ownerA))
        assertEquals(2, prefs.commitCount)
        assertEquals(2, revisions)
        assertEquals(retryNext, prefs.getString(KEY_OWNER, null))
        assertEquals(retryNext, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(preRetired, ownerA), prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertEquals(setOf(preRetired, ownerA), prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertFalse(pointer.ensurePersisted(failedNext))
        assertFalse(pointer.ensurePersisted(ownerA))
    }

    @Test
    fun recoveryAcquireAfterFailedClearDoesNotFlushUnconfirmedClearedOwners() {
        val prefs = FakeSearchPrefs()
        val ownerA = UUID.randomUUID().toString()
        val failedNext = UUID.randomUUID().toString()
        val recovered = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, ownerA)
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = Any(),
                onRevisionBump = {},
                generateOwner = sequenceGenerator(failedNext, recovered),
            )

        prefs.failNextCommit = true
        assertFalse(pointer.clear(ownerA))
        assertEquals(failedNext, prefs.getString(KEY_OWNER, null))
        assertEquals(setOf(ownerA), prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertEquals(ownerA, prefs.diskSnapshot[KEY_OWNER])
        assertNull(prefs.diskSnapshot[KEY_CLEARED_OWNERS])

        val (acquired, persisted) = pointer.acquire()
        assertEquals(recovered, acquired)
        assertFalse(persisted)
        assertTrue(pointer.ensurePersisted(recovered))
        assertEquals(recovered, prefs.getString(KEY_OWNER, null))
        assertEquals(recovered, prefs.diskSnapshot[KEY_OWNER])
        assertNull(prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertNull(prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertFalse(pointer.ensurePersisted(failedNext))
        assertFalse(pointer.ensurePersisted(ownerA))

        val reopenedPrefs = prefs.reopenFromDisk()
        val reopened = SearchOwnerPointer(reopenedPrefs, Any(), onRevisionBump = {})
        assertEquals(recovered to true, reopened.acquire())
        assertNull(reopenedPrefs.getStringSet(KEY_CLEARED_OWNERS, null))
    }

    @Test
    fun failedClearFollowedByExternalOwnerWriteDoesNotOverwriteExternalOwner() {
        val prefs = FakeSearchPrefs()
        val ownerA = UUID.randomUUID().toString()
        val failedNext = UUID.randomUUID().toString()
        val external = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, ownerA)
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = Any(),
                onRevisionBump = {},
                generateOwner = sequenceGenerator(failedNext),
            )

        prefs.failNextCommit = true
        assertFalse(pointer.clear(ownerA))
        prefs.seedCommitted(KEY_OWNER, external)

        assertFalse(pointer.clear(ownerA))
        assertEquals(1, prefs.commitCount)
        assertEquals(external to true, pointer.acquire())
        assertEquals(external, prefs.diskSnapshot[KEY_OWNER])
    }

    @Test
    fun failedClearOfUnpersistedOwnerDoesNotTrustNextOwnerAndRecoversCleanly() {
        val prefs = FakeSearchPrefs()
        val preRetired = UUID.randomUUID().toString()
        val pending = UUID.randomUUID().toString()
        val failedNext = UUID.randomUUID().toString()
        val recovered = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_CLEARED_OWNERS, setOf(preRetired))
        var revisions = 0
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = Any(),
                onRevisionBump = { revisions++ },
                generateOwner = sequenceGenerator(pending, failedNext, recovered),
            )

        val (acquiredPending, persistedPending) = pointer.acquire()
        assertEquals(pending, acquiredPending)
        assertFalse(persistedPending)

        prefs.failNextCommit = true
        assertFalse(pointer.clear(pending))
        assertEquals(1, prefs.commitCount)
        assertEquals(1, revisions)
        assertEquals(failedNext, prefs.getString(KEY_OWNER, null))
        assertNull(prefs.diskSnapshot[KEY_OWNER])

        assertFalse(pointer.ensurePersisted(pending))
        assertFalse(pointer.ensurePersisted(failedNext))
        assertFalse(pointer.clear(pending))

        val restartedPrefs = prefs.reopenFromDisk()
        val restarted = SearchOwnerPointer(restartedPrefs, Any(), onRevisionBump = {})
        val (restartedOwner, restartedPersisted) = restarted.acquire()
        assertNotEquals(failedNext, restartedOwner)
        assertFalse(restartedPersisted)
        assertEquals(setOf(preRetired), restartedPrefs.getStringSet(KEY_CLEARED_OWNERS, null))

        val (nextAcquired, nextPersisted) = pointer.acquire()
        assertEquals(recovered, nextAcquired)
        assertFalse(nextPersisted)
        assertTrue(pointer.ensurePersisted(recovered))
        assertEquals(recovered, prefs.getString(KEY_OWNER, null))
        assertEquals(recovered, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(preRetired), prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertEquals(setOf(preRetired), prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertFalse(pointer.ensurePersisted(failedNext))
    }

    @Test
    fun failedClearOfPersistedOwnerThenUnpersistedClearDoesNotLeakFailedClearedOwner() {
        val prefs = FakeSearchPrefs()
        val ownerA = UUID.randomUUID().toString()
        val failedNext = UUID.randomUUID().toString()
        val pendingB = UUID.randomUUID().toString()
        val ownerC = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, ownerA)
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = Any(),
                onRevisionBump = {},
                generateOwner = sequenceGenerator(failedNext, pendingB, ownerC),
            )

        prefs.failNextCommit = true
        assertFalse(pointer.clear(ownerA))
        val (acquiredB, persistedB) = pointer.acquire()
        assertEquals(pendingB, acquiredB)
        assertFalse(persistedB)

        assertTrue(pointer.clear(pendingB))
        assertEquals(ownerC, prefs.getString(KEY_OWNER, null))
        assertEquals(ownerC, prefs.diskSnapshot[KEY_OWNER])
        assertNull(prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertNull(prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertFalse(pointer.ensurePersisted(failedNext))
    }

    @Test
    fun failedClearBlocksPendingCheckAndCleanupFromDeletingLiveOwner() {
        val prefs = FakeSearchPrefs()
        val lock = Any()
        val ownerA = UUID.randomUUID().toString()
        val failedNext = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, ownerA)
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = lock,
                onRevisionBump = {},
                generateOwner = sequenceGenerator(failedNext),
            )

        prefs.failNextCommit = true
        assertFalse(pointer.clear(ownerA))
        assertEquals(failedNext, prefs.getString(KEY_OWNER, null))
        assertEquals(setOf(ownerA), prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertEquals(ownerA, prefs.diskSnapshot[KEY_OWNER])
        assertNull(prefs.diskSnapshot[KEY_CLEARED_OWNERS])

        // Path 1A: neither pending inspection nor cleanup may delete ownerA or commit failedNext.
        assertFalse(pointer.hasPendingClearedOwners())
        val deletedCalls = mutableListOf<String>()
        val deleted =
            cleanupClearedSearchDatabases(
                prefs = prefs,
                lock = lock,
                hasDatabaseFiles = { true },
                deleteDatabase = { retired ->
                    deletedCalls += retired
                    true
                },
                ownerPointer = pointer,
            )
        assertTrue(deleted.isEmpty())
        assertTrue(deletedCalls.isEmpty())
        assertEquals(1, prefs.commitCount)
        assertEquals(ownerA, prefs.diskSnapshot[KEY_OWNER])
        assertNull(prefs.diskSnapshot[KEY_CLEARED_OWNERS])
    }

    @Test
    fun concurrentFailedClearDuringCleanupSkipsCommitAndPreservesDurableOwner() {
        val prefs = FakeSearchPrefs()
        val lock = Any()
        val ownerA = UUID.randomUUID().toString()
        val oldOwner = UUID.randomUUID().toString()
        val failedNext = UUID.randomUUID().toString()
        val retryNext = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, ownerA)
        prefs.seedCommitted(KEY_CLEARED_OWNERS, setOf(oldOwner))
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = lock,
                onRevisionBump = {},
                generateOwner = sequenceGenerator(failedNext, retryNext),
            )
        assertTrue(pointer.hasPendingClearedOwners())

        // Path 1B: clear(ownerA) fails while cleanup is deleting oldOwner outside lock.
        val deletedCalls = mutableListOf<String>()
        var oldOwnerDeleted = false
        val firstCleanup =
            cleanupClearedSearchDatabases(
                prefs = prefs,
                lock = lock,
                hasDatabaseFiles = { id -> id == oldOwner && !oldOwnerDeleted || id == ownerA },
                deleteDatabase = { retired ->
                    deletedCalls += retired
                    assertEquals(oldOwner, retired)
                    oldOwnerDeleted = true
                    prefs.failNextCommit = true
                    assertFalse(pointer.clear(ownerA))
                    true
                },
                ownerPointer = pointer,
            )
        assertTrue(firstCleanup.isEmpty())
        assertEquals(listOf(oldOwner), deletedCalls)
        assertEquals(1, prefs.commitCount)
        assertEquals(ownerA, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(oldOwner), prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertFalse(pointer.hasPendingClearedOwners())

        // Once retry clear(ownerA) succeeds, oldOwner is idempotently pruned and ownerA is eligible.
        assertTrue(pointer.clear(ownerA))
        assertEquals(retryNext, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(oldOwner, ownerA), prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertTrue(pointer.hasPendingClearedOwners())

        val secondCleanupCalls = mutableListOf<String>()
        val secondCleanup =
            cleanupClearedSearchDatabases(
                prefs = prefs,
                lock = lock,
                hasDatabaseFiles = { id -> id == ownerA },
                deleteDatabase = { retired ->
                    secondCleanupCalls += retired
                    true
                },
                ownerPointer = pointer,
            )
        assertEquals(setOf(oldOwner, ownerA), secondCleanup)
        assertEquals(listOf(ownerA), secondCleanupCalls)
        assertNull(prefs.diskSnapshot[KEY_CLEARED_OWNERS])
    }

    @Test
    fun failedClearThenFailedRecoveryEnsureStillAllowsRetryClear() {
        val prefs = FakeSearchPrefs()
        val ownerA = UUID.randomUUID().toString()
        val preRetired = UUID.randomUUID().toString()
        val failedNext = UUID.randomUUID().toString()
        val failedRecovery = UUID.randomUUID().toString()
        val retryNext = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, ownerA)
        prefs.seedCommitted(KEY_CLEARED_OWNERS, setOf(preRetired))
        var revisions = 0
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = Any(),
                onRevisionBump = { revisions++ },
                generateOwner = sequenceGenerator(failedNext, failedRecovery, retryNext),
            )

        prefs.failNextCommit = true
        assertFalse(pointer.clear(ownerA))
        val (fresh, persisted) = pointer.acquire()
        assertEquals(failedRecovery, fresh)
        assertFalse(persisted)

        prefs.failNextCommit = true
        assertFalse(pointer.ensurePersisted(fresh))
        assertEquals(2, revisions)
        assertFalse(pointer.ensurePersisted(fresh))
        assertFalse(pointer.ensurePersisted(failedNext))
        assertFalse(pointer.ensurePersisted(ownerA))
        assertFalse(pointer.hasPendingClearedOwners())
        assertEquals(ownerA, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(preRetired), prefs.diskSnapshot[KEY_CLEARED_OWNERS])

        assertTrue(pointer.clear(ownerA))
        assertEquals(3, revisions)
        assertEquals(retryNext, prefs.getString(KEY_OWNER, null))
        assertEquals(retryNext, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(preRetired, ownerA), prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertEquals(setOf(preRetired, ownerA), prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertTrue(pointer.hasPendingClearedOwners())
    }

    @Test
    fun consecutiveFailedClearsKeepDurableOwnerAndThirdAttemptSucceeds() {
        val prefs = FakeSearchPrefs()
        val lock = Any()
        val ownerA = UUID.randomUUID().toString()
        val preRetired = UUID.randomUUID().toString()
        val failedNext1 = UUID.randomUUID().toString()
        val failedNext2 = UUID.randomUUID().toString()
        val succeededNext = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, ownerA)
        prefs.seedCommitted(KEY_CLEARED_OWNERS, setOf(preRetired))
        var revisions = 0
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = lock,
                onRevisionBump = { revisions++ },
                generateOwner = sequenceGenerator(failedNext1, failedNext2, succeededNext),
            )

        prefs.failNextCommit = true
        assertFalse(pointer.clear(ownerA))
        assertEquals(1, revisions)
        assertFalse(pointer.hasPendingClearedOwners())
        assertEquals(ownerA, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(preRetired), prefs.diskSnapshot[KEY_CLEARED_OWNERS])

        prefs.failNextCommit = true
        assertFalse(pointer.clear(ownerA))
        assertEquals(2, revisions)
        assertFalse(pointer.ensurePersisted(failedNext1))
        assertFalse(pointer.ensurePersisted(failedNext2))
        assertFalse(pointer.ensurePersisted(ownerA))
        assertFalse(pointer.hasPendingClearedOwners())
        assertTrue(
            cleanupClearedSearchDatabases(
                prefs = prefs,
                lock = lock,
                hasDatabaseFiles = { true },
                deleteDatabase = { error("Must not delete while dirty") },
                ownerPointer = pointer,
            ).isEmpty(),
        )
        assertEquals(ownerA, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(preRetired), prefs.diskSnapshot[KEY_CLEARED_OWNERS])

        assertTrue(pointer.clear(ownerA))
        assertEquals(3, revisions)
        assertEquals(succeededNext, prefs.getString(KEY_OWNER, null))
        assertEquals(succeededNext, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(preRetired, ownerA), prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertEquals(setOf(preRetired, ownerA), prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertTrue(pointer.hasPendingClearedOwners())
    }

    @Test
    fun failedCleanupCommitMarksClearedOwnersDirtyUntilRecovered() {
        val prefs = FakeSearchPrefs()
        val lock = Any()
        val ownerA = UUID.randomUUID().toString()
        val oldOwner = UUID.randomUUID().toString()
        val nextOwner = UUID.randomUUID().toString()
        prefs.seedCommitted(KEY_OWNER, ownerA)
        prefs.seedCommitted(KEY_CLEARED_OWNERS, setOf(oldOwner))
        val pointer =
            SearchOwnerPointer(
                prefs = prefs,
                lock = lock,
                onRevisionBump = {},
                generateOwner = sequenceGenerator(nextOwner),
            )

        prefs.failNextCommit = true
        val result =
            cleanupClearedSearchDatabases(
                prefs = prefs,
                lock = lock,
                hasDatabaseFiles = { true },
                deleteDatabase = { true },
                ownerPointer = pointer,
            )
        assertTrue(result.isEmpty())
        assertNull(prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertEquals(setOf(oldOwner), prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertFalse(pointer.hasPendingClearedOwners())

        assertTrue(pointer.clear(ownerA))
        assertEquals(nextOwner, prefs.diskSnapshot[KEY_OWNER])
        assertEquals(setOf(oldOwner, ownerA), prefs.diskSnapshot[KEY_CLEARED_OWNERS])
        assertTrue(pointer.hasPendingClearedOwners())
    }
}
