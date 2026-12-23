package app.hermes.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MobileRegistrationTest {
    private class FakeSharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any>()
        private val listeners = linkedSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(
            key: String,
            defValue: String?,
        ): String? = data[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(
            key: String,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(
            key: String,
            defValue: Int,
        ): Int = data[key] as? Int ?: defValue

        override fun getLong(
            key: String,
            defValue: Long,
        ): Long = data[key] as? Long ?: defValue

        override fun getFloat(
            key: String,
            defValue: Float,
        ): Float = data[key] as? Float ?: defValue

        override fun getBoolean(
            key: String,
            defValue: Boolean,
        ): Boolean = data[key] as? Boolean ?: defValue

        override fun contains(key: String): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private var clearAll = false

                override fun putString(
                    key: String,
                    value: String?,
                ): SharedPreferences.Editor = apply { pending[key] = value }

                override fun putStringSet(
                    key: String,
                    values: MutableSet<String>?,
                ): SharedPreferences.Editor = apply { pending[key] = values?.toSet() }

                override fun putInt(
                    key: String,
                    value: Int,
                ): SharedPreferences.Editor = apply { pending[key] = value }

                override fun putLong(
                    key: String,
                    value: Long,
                ): SharedPreferences.Editor = apply { pending[key] = value }

                override fun putFloat(
                    key: String,
                    value: Float,
                ): SharedPreferences.Editor = apply { pending[key] = value }

                override fun putBoolean(
                    key: String,
                    value: Boolean,
                ): SharedPreferences.Editor = apply { pending[key] = value }

                override fun remove(key: String): SharedPreferences.Editor = apply { pending[key] = null }

                override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

                override fun commit(): Boolean {
                    if (clearAll) data.clear()
                    val changed = mutableListOf<String>()
                    for ((k, v) in pending) {
                        if (v == null) {
                            if (data.remove(k) != null) changed += k
                        } else {
                            data[k] = v
                            changed += k
                        }
                    }
                    changed.forEach { k -> listeners.forEach { it.onSharedPreferenceChanged(this@FakeSharedPreferences, k) } }
                    return true
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            listeners += listener
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            listeners -= listener
        }
    }

    @Test
    fun activeDeviceIdOnlyMatchesRegisteredStateAndSeparatesPauseFromWithdrawal() {
        val prefs = FakeSharedPreferences()
        val reg = MobileRegistration(prefs, "planner", previous = false)
        val initialRev = MobileRegistration.revision.value

        assertNull(reg.activeDeviceId)
        assertFalse(reg.registered)
        assertFalse(reg.paused)

        // Incomplete pairing: deviceId present for withdrawal, but activeDeviceId stays null.
        reg.prepare("android-dev1", withdrawing = false)
        assertTrue(reg.incompletePairing)
        assertEquals("android-dev1", reg.deviceId)
        assertNull(reg.activeDeviceId)
        assertTrue(MobileRegistration.revision.value > initialRev)

        // Complete pairing -> activeDeviceId becomes non-null.
        reg.acknowledge("android-dev1", withdrawn = false)
        assertTrue(reg.registered)
        assertEquals("android-dev1", reg.activeDeviceId)
        assertFalse(reg.paused)

        // Pause keeps registration active without withdrawing.
        reg.setPaused(true)
        assertTrue(reg.registered)
        assertTrue(reg.paused)
        assertEquals("android-dev1", reg.activeDeviceId)
        assertFalse(reg.withdrawn)
        assertFalse(reg.withdrawalPending)

        // Resume clears paused flag.
        reg.setPaused(false)
        assertFalse(reg.paused)

        // Offline withdrawal marks withdrawalPending, clears paused and activeDeviceId.
        reg.setPaused(true)
        reg.prepare("android-dev1", withdrawing = true)
        assertTrue(reg.withdrawalPending)
        assertFalse(reg.paused)
        assertNull(reg.activeDeviceId)
        assertTrue(runCatching { reg.prepare("android-dev1", withdrawing = false) }.isFailure)

        // Confirm withdrawal -> withdrawn, activeDeviceId stays null, normal listen blocked without explicit reset.
        reg.acknowledge("android-dev1", withdrawn = true)
        assertTrue(reg.withdrawn)
        assertNull(reg.activeDeviceId)
        assertTrue(runCatching { reg.prepare("android-dev1", withdrawing = false, resetting = false) }.isFailure)

        // Explicit manual re-pair with resetting=true succeeds and clears retired_unverified.
        prefs.edit().putBoolean("current:planner:retired_unverified", true).commit()
        reg.prepare("android-dev1", withdrawing = false, resetting = true)
        assertTrue(reg.incompletePairing)
        assertNull(reg.activeDeviceId)
        reg.acknowledge("android-dev1", withdrawn = false)
        assertTrue(reg.registered)
        assertEquals("android-dev1", reg.activeDeviceId)
        assertFalse(prefs.getBoolean("current:planner:retired_unverified", false))
    }

    @Test
    fun permanentWithdrawalPreservesPendingAndRecentReceiptsAndAllowsIncompletePairingRevoke() {
        val prefs = FakeSharedPreferences()
        val reg = MobileRegistration(prefs, "planner", previous = false)
        val receipts = MobileReceiptLog(prefs, "planner")
        val binding = MobileBinding("android-dev1", "t".repeat(40))

        // Incomplete pairing can be directly withdrawn.
        reg.prepare(binding.id, withdrawing = false)
        assertTrue(reg.incompletePairing)
        reg.prepare(binding.id, withdrawing = true)
        assertTrue(reg.withdrawalPending)
        reg.acknowledge(binding.id, withdrawn = true)
        assertTrue(reg.withdrawn)

        // Re-pair and create both a settled receipt and an unconfirmed pending receipt.
        reg.prepare(binding.id, withdrawing = false, resetting = true)
        reg.acknowledge(binding.id, withdrawn = false)
        val task1 = MobileTask("req-settled", "1".repeat(32), "calendar.events", org.json.JSONObject())
        val r1 = receipts.prepare(binding, task1, mobileResult("succeeded"))
        receipts.settle(binding, r1)
        val task2 = MobileTask("req-pending", "2".repeat(32), "calendar.create", org.json.JSONObject())
        receipts.prepare(binding, task2, mobileResult("succeeded"))
        assertTrue(receipts.hasPending)
        assertEquals(listOf("req-pending"), reg.pendingReceiptIds())

        // Permanent withdrawal MUST NOT erase pending or recent receipt ledgers.
        reg.prepare(binding.id, withdrawing = true)
        reg.acknowledge(binding.id, withdrawn = true)
        assertTrue(reg.withdrawn)
        assertTrue(receipts.hasPending)
        assertEquals(1, receipts.outstanding(binding).size)
        assertNotNull(receipts.previous(binding, task1))

        // Only explicit user acknowledgment clears the pending receipt prompt.
        val dismissed = reg.acknowledgeUnverifiedReceipts()
        assertEquals(listOf("req-pending"), dismissed)
        assertFalse(receipts.hasPending)
        assertNotNull(receipts.previous(binding, task1))
    }

    @Test
    fun pollFailureClassificationPrioritizesProtocolAndApiErrorsBeforeIoException() {
        assertEquals(MobilePollFailureKind.AuthExpired, classifyMobilePollFailure(MobileDeviceTokenRequiredException()))
        assertEquals(MobilePollFailureKind.TokenRejected, classifyMobilePollFailure(MobileDeviceTokenRejectedException()))
        assertEquals(MobilePollFailureKind.RetryableBusy, classifyMobilePollFailure(MobileConnectorBusyException()))
        assertEquals(MobilePollFailureKind.Terminal, classifyMobilePollFailure(MobileConnectorConflictException("stale lease")))
        assertEquals(MobilePollFailureKind.AuthExpired, classifyMobilePollFailure(ApiException("expired", 401)))
        assertEquals(MobilePollFailureKind.TokenRejected, classifyMobilePollFailure(ApiException("denied", 403)))
        assertEquals(MobilePollFailureKind.Terminal, classifyMobilePollFailure(ApiException("missing", 404)))
        assertEquals(MobilePollFailureKind.RetryableBusy, classifyMobilePollFailure(ApiException("rate", 429)))
        assertEquals(MobilePollFailureKind.RetryableBusy, classifyMobilePollFailure(ApiException("busy", 503)))
        assertEquals(MobilePollFailureKind.RetryableBusy, classifyMobilePollFailure(ApiException("deferred")))
        assertEquals(MobilePollFailureKind.RetryableNetwork, classifyMobilePollFailure(IOException("offline")))
    }

    @Test
    fun actionScopeMergesIntoExistingWireRegistrationWithoutDroppingGrants() {
        val base =
            ConnectorWireRegistration(
                grants = setOf("location.read", "calendar.read"),
                calendarAliases = listOf(ConnectorCalendarAlias("cal-work", "工作", writable = false)),
            )
        val withReminders = base.withActionScope(MobileActionScope(), alias = null)
        assertEquals(setOf("location.read", "calendar.read", "alarms.manage"), withReminders.grants)
        assertEquals(base.calendarAliases, withReminders.calendarAliases)

        val calScope = MobileActionScope(WritableCalendar(7L, "私人日历", "fp-7"))
        val withCal = base.withActionScope(calScope, alias = "opaque-alias")
        assertEquals(setOf("location.read", "calendar.read", "calendar.write"), withCal.grants)
        val added = withCal.calendarAliases.firstOrNull { it.id == "opaque-alias" }
        assertNotNull(added)
        assertEquals("指定日历", added?.title)
        assertTrue(added?.writable == true)
        assertTrue(withCal.calendarAliases.any { it.id == "cal-work" && !it.writable })
    }

    @Test
    fun withdrawnRegistrationAcceptsNewDeviceIdOnlyOnExplicitReset() {
        val prefs = FakeSharedPreferences()
        val reg = MobileRegistration(prefs, "planner", previous = false)
        reg.prepare("android-old", withdrawing = false)
        reg.acknowledge("android-old", withdrawn = false)

        // Marking withdrawal before Keystore access exits "registered" immediately.
        reg.prepare("android-old", withdrawing = true)
        assertFalse(reg.registered)
        assertTrue(reg.withdrawalPending)
        assertNull(reg.activeDeviceId)

        reg.acknowledge("android-old", withdrawn = true)
        assertTrue(reg.withdrawn)
        assertTrue(runCatching { reg.prepare("android-new", withdrawing = false, resetting = false) }.isFailure)

        // Manual re-pair after key loss (withdrawn + resetting=true) accepts a fresh derived deviceId.
        reg.prepare("android-new", withdrawing = false, resetting = true)
        assertEquals("android-new", reg.deviceId)
        reg.acknowledge("android-new", withdrawn = false)
        assertEquals("android-new", reg.activeDeviceId)
    }
}
