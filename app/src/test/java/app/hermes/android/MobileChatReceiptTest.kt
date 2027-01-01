package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileChatReceiptTest {
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val binding = MobileBinding("device-1", "test-only")
    private val subject = MobileGrantSubject("https://example.test", "account", binding.id, "rose")
    private val registration = MobileRegistration(prefs, subject.botProfile, false)
    private val log = MobileReceiptLog(prefs, subject.botProfile)
    private val first = MobileTask("receipt-a", "lease-a", "health.summary", JSONObject())
    private val second = MobileTask("receipt-b", "lease-b", "timers.start", JSONObject())
    private val result = JSONObject().put("status", "succeeded")

    private fun paired() {
        registration.prepare(binding.id, withdrawing = false)
        registration.acknowledge(binding.id, withdrawn = false)
    }

    @Test
    fun noHandoffOrBackgroundRequiredAndAnInFlightPostDoesNotInviteReview() {
        paired()
        val key = requireNotNull(log.reserve(binding, first))
        val before = MobileRegistration.revision.value
        try {
            log.prepare(binding, first, result)
            assertTrue(log.reviewable().isEmpty())
        } finally {
            log.release(key)
        }
        assertTrue(MobileRegistration.revision.value > before)
        val row = log.reviewable().single()
        assertEquals(first.id, row.id)
        assertEquals(row, MobileReceiptLog(prefs, subject.botProfile).reviewable().single())
    }

    @Test
    fun selectingOnePreservesOtherOutstandingReceiptsAndManualPause() {
        paired()
        registration.setPaused(true)
        val original = log.prepare(binding, first, result, parallel = true)
        val selected = log.reviewable().single()
        val other = log.prepare(binding, second, result, parallel = true)
        assertEquals(listOf(original), log.forVerification(binding, selected))
        assertEquals(listOf(original, other), log.forVerification(binding, null))
        assertTrue(log.dismissReviewed(binding, selected))
        assertFalse(log.dismissReviewed(binding, selected))
        assertTrue(registration.paused)
        assertEquals(listOf(other), log.outstanding(binding))
        assertNull(log.previous(binding, first))
        assertNull(log.reserve(binding, first))
    }

    @Test
    fun checkingALaterItemOnlySettlesThatRecord() {
        paired()
        val original = log.prepare(binding, first, result)
        val other = log.prepare(binding, second, result, parallel = true)
        val selected = log.reviewable().last()
        val matched = log.forVerification(binding, selected).single()
        assertEquals(other, matched)
        val before = MobileRegistration.revision.value
        log.settle(binding, matched, selected)
        assertTrue(MobileRegistration.revision.value > before)
        assertEquals(other, log.previous(binding, second))
        assertEquals(listOf(original), log.outstanding(binding))
    }

    @Test
    fun temporaryCleanupKeepsThePendingResultReviewableWithoutRePairing() {
        registration.prepare(binding.id, withdrawing = false)
        registration.temporary(binding.id)
        log.prepare(binding, first, result)
        assertTrue(log.reviewable().isEmpty())
        registration.clearTemporary(binding.id)
        assertFalse(registration.registered)
        assertTrue(log.dismissReviewed(binding, log.reviewable().single()))
        assertNull(registration.deviceId)
        assertFalse(registration.registered)
    }

    @Test
    fun epochChangesAndReplacementRowsCannotInheritAnOldButton() {
        paired()
        val original = log.prepare(binding, first, result)
        val beforeStop = log.reviewable().single()
        registration.setPaused(true)
        assertThrows(IllegalStateException::class.java) { log.settle(binding, original, beforeStop) }
        assertFalse(log.dismissReviewed(binding, beforeStop))
        val beforeReplacement = log.reviewable().single()
        prefs.edit().remove("current:rose:pending").commit()
        val changed = log.prepare(binding, first, JSONObject().put("status", "failed"))
        assertNotEquals(beforeReplacement, log.reviewable().single())
        assertThrows(IllegalStateException::class.java) { log.forVerification(binding, beforeReplacement) }
        assertFalse(log.dismissReviewed(binding, beforeReplacement))
        assertEquals(listOf(changed), log.outstanding(binding))
        val beforeRetirement = log.reviewable().single()
        prefs.edit().putString("current:rose:receipt_epoch", "next").commit()
        assertFalse(MobileReceiptLog(prefs, "rose").dismissReviewed(binding, beforeRetirement))
        assertEquals(listOf(first.id), registration.pendingReceiptIds())
    }

    @Test
    fun oldLoginRoleOrViewCannotUseANewerResultEvenForTheSameId() {
        paired()
        log.prepare(binding, first, result)
        var visible = true
        val focus = MobileReceiptFocus(log.reviewable().single(), subject, 9L, 5L) { visible }
        assertTrue(focus.current(subject, 9L, 5L))
        assertFalse(focus.current(subject.copy(accountIdentity = "other"), 9L, 5L))
        assertFalse(focus.current(subject.copy(serverOrigin = "https://other.test"), 9L, 5L))
        assertFalse(focus.current(subject.copy(botProfile = "other"), 9L, 5L))
        assertFalse(focus.current(subject.copy(deviceId = "other"), 9L, 5L))
        assertFalse(focus.current(subject, 10L, 5L))
        assertFalse(focus.current(subject, 9L, 6L))
        visible = false
        assertFalse(focus.current(subject, 9L, 5L))
        assertEquals(listOf(first.id), registration.pendingReceiptIds())
    }

    @Test
    fun sameConversationWithRenewedAccessMustReopenItsReview() =
        runBlocking {
            paired()
            log.prepare(binding, first, result)
            var revision = 0L
            val original = revision
            val focus = MobileReceiptFocus(log.reviewable().single(), subject, 9L, 5L, visible = { revision == original }) { true }
            focus.checkVisible()
            revision++
            assertTrue(runCatching { focus.checkVisible() }.exceptionOrNull() is IllegalStateException)
            assertTrue(log.hasPending)
        }

    @Test
    fun onlyTheSelectedReportCanOfferManualReview() {
        paired()
        log.prepare(binding, first, result)
        val focus = MobileReceiptFocus(log.reviewable().single(), subject, 9L, 5L) { true }
        val status = MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE
        val item = MobileReceiptVerificationItem(first.id, binding.id, status, "private")
        val report = MobileReceiptVerificationReport(binding.id, listOf(item))
        assertEquals(status, focus.result(report))
        assertThrows(IllegalStateException::class.java) { focus.result(report.copy(deviceId = "other")) }
        assertThrows(IllegalStateException::class.java) { focus.result(report.copy(items = listOf(item.copy(receiptId = second.id)))) }
        assertThrows(IllegalArgumentException::class.java) { focus.result(report.copy(items = listOf(item, item))) }
        assertTrue(log.hasPending)
    }

    @Test
    fun titleUsesLocalizedKnownOperationOrOrdinalWithoutExposingReceiptContents() {
        paired()
        log.prepare(binding, first, result)
        val focus = MobileReceiptFocus(log.reviewable().single(), subject, 9L, 5L) { true }
        val entry =
            MobileExecutionLedgerEntry(
                "entry",
                first.id,
                subject,
                MobileCapability.HEALTH,
                MobileOperationType.READ,
                first.operation,
                "private scope",
                null,
                true,
                MobileExecutionStatus.FAILED,
                1744106400000L,
                error = "private error",
                summary = "private result",
            )
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            val ctx = TestXmlResources.contextFor(locale)
            val title = receiptTitle(ctx, locale, "Rose", focus, listOf(entry), 1, 2)
            assertTrue(title.contains(localizedMobileOperation(ctx, first.operation, locale)))
            assertTrue(title.contains("Rose"))
            assertFalse(title.contains("private"))
            assertFalse(title.contains(first.id))
            val unknown = receiptTitle(ctx, locale, "Rose", focus, emptyList(), 1, 2)
            val otherBot = entry.copy(subject = subject.copy(botProfile = "other"))
            assertEquals(unknown, receiptTitle(ctx, locale, "Rose", focus, listOf(otherBot), 1, 2))
            assertEquals(unknown, receiptTitle(ctx, locale, "Rose", focus, listOf(entry, entry), 1, 2))
            assertNotEquals(unknown, receiptTitle(ctx, locale, "Rose", focus, emptyList(), 2, 2))
            if (locale == HermesLocale.AR) assertTrue(title.contains("\u2068Rose\u2069"))
        }
    }

    @Test
    fun damagedPreferenceTypeDoesNotCrashChatOrClearAnyEvidence() {
        paired()
        log.prepare(binding, first, result)
        val before = prefs.all
        for (bad in listOf("pending", "stop_epoch")) {
            val source =
                object : android.content.SharedPreferences by prefs {
                    override fun getString(
                        key: String?,
                        defValue: String?,
                    ): String? = if (key == "current:rose:$bad") throw ClassCastException() else prefs.getString(key, defValue)

                    override fun getLong(
                        key: String?,
                        defValue: Long,
                    ): Long = if (key == "current:rose:$bad") throw ClassCastException() else prefs.getLong(key, defValue)
                }
            val damaged = MobileReceiptLog(source, "rose")
            assertTrue(damaged.hasPending)
            assertTrue(damaged.reviewable().isEmpty())
            assertEquals(before, prefs.all)
        }
    }
}
