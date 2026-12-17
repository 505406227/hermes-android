package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class SettingsRecoveryTest {
    @Test fun locationPreviewRechecksTheSelectedLifetimeAndMonotonicClock() {
        val sample = PhonePlace(PhoneLocationPrecision.APPROXIMATE, "city", "示例", 10L)
        val minute = TimeUnit.MINUTES.toNanos(1)
        assertFalse(sample.canReuse(9, 9))
        assertFalse(sample.canReuse(10, 0))
        assertFalse(sample.canReuse(10 + 2 * minute, 1))
        assertTrue(sample.canReuse(10 + 2 * minute, 2))
        assertTrue(sample.canReuse(10 + 9 * minute, 9))
        assertFalse(sample.canReuse(11 + 9 * minute, 9))
    }

    @Test fun systemPickerMayOnlyGrantTheRequestedAccessToTheSameUnchangedFolder() {
        val initial = folderSelectionKey("one", "bot", null, false)
        assertEquals(initial, folderSelectionKey("one", "bot", null, false))
        assertNotEquals(initial, folderSelectionKey("two", "bot", null, false))
        assertNotEquals(initial, folderSelectionKey("one", "other", null, false))
        assertNotEquals(initial, folderSelectionKey("one", "bot", "changed", false))
        assertNotEquals(initial, folderSelectionKey("one", "bot", null, true))
        assertTrue(PhoneAssistPolicy.affectsPolicy(null))
        assertTrue(PhoneAssistPolicy.affectsPolicy("allow_dashboard_phone_assist"))
        assertTrue(PhoneAssistPolicy.affectsPolicy("phone_assist_read"))
        assertFalse(PhoneAssistPolicy.affectsPolicy("unrelated"))
    }

    @Test fun refreshingTemporaryStorageRespectsExclusionsAndDoesNotSelectNewAreas() {
        val next = TemporaryReview(TemporaryArea.entries.map { TemporaryGroup(it, emptyList()) }, incomplete = false)
        assertEquals(TemporaryArea.entries.toSet(), next.selectedAreas(null))
        assertTrue(next.selectedAreas(emptyList()).isEmpty())
        val choices = listOf(TemporaryArea.Audio.name, "removed")
        assertEquals(setOf(TemporaryArea.Audio), next.selectedAreas(choices))
        val unavailable = TemporaryReview(listOf(TemporaryGroup(TemporaryArea.Exports, emptyList())), incomplete = true)
        assertTrue(unavailable.selectedAreas(choices).isEmpty())
    }

    @Test fun stalePromptEditsNeverReplaceAReorderedRemovedOrChangedRow() {
        val original = PromptBlock("同名", "内容")
        val different = original.copy(body = "新内容")
        val ticket = promptBlockTicket(1, original)
        assertEquals(1, listOf(different, original).editingIndex(ticket))
        assertNull(listOf(original, different).editingIndex(ticket))
        assertNull(listOf(original).editingIndex(ticket))
        assertNull(listOf(different, original.copy(enabled = false)).editingIndex(ticket))
        assertNull(listOf(original).editingIndex("new"))
        assertFalse(ticket.contains(original.body))
    }

    @Test fun exportUsesTheReviewedAccountTemplateAndExactBytes() {
        val first = SavedPrompt("甲", listOf(PromptBlock(body = "一")))
        val second = SavedPrompt("乙", listOf(PromptBlock(body = "二")), snippet = true)
        val library = listOf(first, second)
        val single = requireNotNull(promptExportText(library, "1"))
        assertEquals(listOf(second), decodePromptLibrary(single))
        assertEquals(library, decodePromptLibrary(requireNotNull(promptExportText(library, "all"))))
        assertEquals(listOf(dailyPrompt), decodePromptLibrary(requireNotNull(promptExportText(emptyList(), "daily"))))
        assertNull(promptExportText(emptyList(), "all"))
        assertNull(promptExportText(listOf(first), "1"))
        assertNull(promptExportText(library, "-1"))
        val proof = exportProof("one", single)
        assertEquals(proof, exportProof("one", requireNotNull(promptExportText(library, "1"))))
        assertNotEquals(proof, exportProof("two", single))
        assertNotEquals(proof, exportProof("one", requireNotNull(promptExportText(library.reversed(), "1"))))
        assertNotEquals(exportProof("ab", "c"), exportProof("a", "bc"))
    }
}
