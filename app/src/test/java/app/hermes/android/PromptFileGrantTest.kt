package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class PromptFileGrantTest {
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val source = BotProfilePreferences(prefs, "fixture")
    private val other = BotProfilePreferences(prefs, "fixture")
    private val first = SavedPrompt("A", listOf(PromptBlock(body = "private")))
    private val second = SavedPrompt("B", listOf(PromptBlock(body = "another")))
    private val shown = listOf(first, second)
    private val login = Any()
    private val grant = SettingsFileGrant("fixture", login, 0, 0L)
    private val reader = promptReader(grant, "alpha")

    @Test
    fun neitherImportNorExportCanFollowADifferentProfileOrLogin() {
        assertTrue(source.saveLibrary(shown, expected = emptyList()))
        val ticket = requireNotNull(promptExportTicket(reader, shown, "0"))
        assertFalse(ticket.contains("private"))
        val rotated = promptReader(SettingsFileGrant("fixture", login, 0, 0L), "alpha")
        assertEquals(reader, rotated)
        assertEquals(listOf(first), decodePromptLibrary(requireNotNull(source.confirmedPromptExport(rotated, ticket))))
        for (changed in listOf(promptReader(grant, "beta"), promptReader(SettingsFileGrant("fixture", Any(), 0, 0L), "alpha"))) {
            assertNotEquals(reader, changed)
            assertNull(source.confirmedPromptExport(changed, ticket))
        }
    }

    @Test
    fun reorderedLibraryBlocksSingleAndAllExportsBeforeTruncation() =
        runTest {
            assertTrue(source.saveLibrary(shown, expected = emptyList()))
            assertTrue(other.saveLibrary(shown.reversed(), expected = shown))
            for (selection in listOf("0", "all")) {
                val ticket = requireNotNull(promptExportTicket(reader, shown, selection))
                var opened = false
                val result =
                    writeReviewedSettings({ true }, { source.confirmedPromptExport(reader, ticket) }) {
                        opened = true
                        ByteArrayOutputStream()
                    }
                assertEquals(SettingsExportResult.Changed, result)
                assertFalse(opened)
            }
            val builtIn = requireNotNull(promptExportTicket(reader, shown, "daily"))
            assertEquals(listOf(dailyPrompt), decodePromptLibrary(requireNotNull(source.confirmedPromptExport(reader, builtIn))))
        }

    @Test
    fun sameNameReplacementDuringOpenCannotWriteEitherVersion() =
        runTest {
            assertTrue(source.saveLibrary(shown, expected = emptyList()))
            val ticket = requireNotNull(promptExportTicket(reader, shown, "0"))
            val destination = ByteArrayOutputStream()
            val changed = listOf(first.copy(blocks = second.blocks), second)
            val result =
                writeReviewedSettings({ true }, { source.confirmedPromptExport(reader, ticket) }) {
                    assertTrue(other.saveLibrary(changed, expected = shown))
                    destination
                }
            assertEquals(SettingsExportResult.Unconfirmed, result)
            assertEquals(0, destination.size())
            val refreshed = requireNotNull(promptExportTicket(reader, changed, "0"))
            assertEquals(promptExportText(changed, "0"), source.confirmedPromptExport(reader, refreshed))
        }
}
