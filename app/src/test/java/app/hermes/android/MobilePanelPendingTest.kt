package app.hermes.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MobilePanelPendingTest {
    private val backing = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val prefs =
        object : SharedPreferences by backing {
            // SharedPreferences.getString throws for non-string entries on Android.
            override fun getString(
                key: String?,
                defValue: String?,
            ): String? = (backing.all[key] ?: defValue) as String?
        }
    private val registration = MobileRegistration(prefs, "rose", false)
    private val slot = "current:rose:pending"

    private fun pair() {
        registration.prepare("phone", withdrawing = false)
        registration.acknowledge("phone", withdrawn = false)
    }

    @Test
    fun readableReceiptsStillRequireTheSameDeviceAndOnlyDismissTheSelectedId() {
        pair()
        assertEquals(emptyList<String>(), registration.readablePendingReceiptIds())
        prefs.edit().putString(slot, "one:a\nsecond:b").commit()
        assertEquals(listOf("one", "second"), registration.readablePendingReceiptIds())
        assertEquals(false, registration.dismissPanelReceipt("one", "another-phone"))
        assertEquals(true, registration.dismissPanelReceipt("one", "phone"))
        assertEquals(listOf("second"), registration.readablePendingReceiptIds())
    }

    @Test
    fun damageWhileConfirmationIsOpenCannotClearTheRecordOrCreateADismissal() {
        pair()
        prefs.edit().putString(slot, "one:a").commit()
        assertEquals(listOf("one"), registration.readablePendingReceiptIds())
        prefs.edit().putInt(slot, 77).commit()
        val before = prefs.all
        assertNull(registration.dismissPanelReceipt("one", "phone"))
        assertNull(registration.readablePendingReceiptIds())
        assertThrows(ClassCastException::class.java) { registration.pendingReceiptIds() }
        assertEquals(before, prefs.all)
        assertTrue(registration.hasPendingReceipts)
    }

    @Test
    fun pauseAndWithdrawalKeepUnreadableEvidenceAcrossReopenWithoutTouchingOtherBots() {
        pair()
        prefs
            .edit()
            .putInt(slot, 77)
            .putString("current:lily:pending", "second:b")
            .commit()
        registration.setPaused(true)
        assertTrue(registration.paused)
        registration.prepare("phone", withdrawing = true)
        val reopened = MobileRegistration(prefs, "rose", false)
        assertTrue(reopened.permanentWithdrawalPending)
        assertFalse(reopened.registered)
        assertNull(reopened.readablePendingReceiptIds())
        reopened.acknowledge("phone", withdrawn = true)
        assertTrue(reopened.withdrawn)
        assertTrue(reopened.hasPendingReceipts)
        assertEquals(77, prefs.getInt(slot, 0))
        assertEquals(listOf("second"), MobileRegistration(prefs, "lily", false).readablePendingReceiptIds())
    }
}
