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
    private class FakeSearchPrefs : SharedPreferences {
        val data = linkedMapOf<String, Any?>()
        var commitCount = 0
        var failNextCommit = false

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
                private val removals = mutableSetOf<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { if (key != null) pending[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = apply { if (key != null) pending[key] = values?.toSet() }

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { if (key != null) pending[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { if (key != null) pending[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { if (key != null) pending[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { if (key != null) pending[key] = value }

                override fun remove(key: String?) = apply { if (key != null) removals += key }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    commitCount++
                    if (failNextCommit) {
                        failNextCommit = false
                        return false
                    }
                    if (cleared) data.clear()
                    removals.forEach(data::remove)
                    data.putAll(pending)
                    return true
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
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

        assertTrue(pointer.ensurePersisted(owner1))
        assertEquals(1, prefs.commitCount)
        assertEquals(owner1, prefs.getString(KEY_OWNER, null))

        assertTrue(pointer.ensurePersisted(owner2))
        assertEquals(1, prefs.commitCount)
        assertEquals(0, revisions)
    }

    @Test
    fun existingValidOwnerIsReturnedWithoutCommitAndCorruptValueGeneratesFreshDeferredOwner() {
        val prefs = FakeSearchPrefs()
        val existing = UUID.randomUUID().toString()
        prefs.data[KEY_OWNER] = existing
        val pointer = SearchOwnerPointer(prefs, Any(), onRevisionBump = {})

        val (acquired, persisted) = pointer.acquire()
        assertEquals(existing, acquired)
        assertTrue(persisted)
        assertEquals(0, prefs.commitCount)

        prefs.data[KEY_OWNER] = "not-a-uuid"
        val (fresh, freshPersisted) = pointer.acquire()
        assertNotEquals(existing, fresh)
        assertFalse(freshPersisted)
        assertEquals(0, prefs.commitCount)
        assertTrue(pointer.ensurePersisted(fresh))
        assertEquals(1, prefs.commitCount)
        assertEquals(fresh, prefs.getString(KEY_OWNER, null))
    }

    @Test
    fun externalOwnerSwapBeforeFirstPersistFailsClosedWithoutOverwriting() {
        val prefs = FakeSearchPrefs()
        val pointer = SearchOwnerPointer(prefs, Any(), onRevisionBump = {})
        val (pending, persisted) = pointer.acquire()
        assertFalse(persisted)

        val external = UUID.randomUUID().toString()
        prefs.data[KEY_OWNER] = external

        assertFalse(pointer.ensurePersisted(pending))
        assertEquals(0, prefs.commitCount)
        assertEquals(external, prefs.getString(KEY_OWNER, null))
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

        // Same unpersisted handle remains closed without spamming commits.
        assertFalse(pointer.ensurePersisted(failedOwner))
        assertEquals(1, prefs.commitCount)

        val (recovered, recoveredPersisted) = pointer.acquire()
        assertNotEquals(failedOwner, recovered)
        assertFalse(recoveredPersisted)
        assertTrue(pointer.ensurePersisted(recovered))
        assertEquals(2, prefs.commitCount)
        assertEquals(recovered, prefs.getString(KEY_OWNER, null))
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
        assertFalse(pointer.ensurePersisted(pending))
        assertNull(prefs.getStringSet(KEY_CLEARED_OWNERS, null))

        // Clearing a persisted owner records it in cleared_owners and rotates to a new UUID.
        assertTrue(pointer.clear(rotated))
        assertEquals(2, prefs.commitCount)
        assertEquals(2, revisions)
        val next = requireNotNull(prefs.getString(KEY_OWNER, null))
        assertNotEquals(rotated, next)
        assertEquals(setOf(rotated), prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertFalse(pointer.ensurePersisted(rotated))
    }
}
