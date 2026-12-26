package app.hermes.android

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PersonalSettingsTransferTest {
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()

    private fun store() =
        PersonalSettingsStore(
            BotProfilePreferences(prefs, "fixture"),
            TranscriptDisplaySettings(prefs),
            HermesThemePreferences(prefs),
        )

    private val document =
        JSONObject()
            .put("format", "hermes-mobile-preferences")
            .put("version", 1)
            .put("templates", encodePromptItems(listOf(SavedPrompt("A", listOf(PromptBlock(body = "test"))))))
            .toString()

    @Test
    fun cancelledRevokedOrStalePlansCannotApply() {
        val owner = store()
        val before = prefs.all
        val plan = owner.preview(document)
        assertEquals(before, prefs.all)
        assertFalse(store().apply(plan))
        var allowed = true
        assertFalse(
            owner.apply(plan) {
                allowed.also { allowed = false }
            },
        )
        assertEquals(before, prefs.all)
        assertTrue(owner.apply(plan))
        assertEquals(plan.after, store().snapshot())
        assertFalse(owner.apply(plan))
        assertEquals(listOf("A"), store().snapshot().templates.map { it.name })
    }

    @Test
    fun returningFromPickerChecksCurrentContentsAndOwner() {
        val owner = store()
        val initial = owner.snapshot().export()
        val proof = exportProof("original", initial)
        assertEquals(initial, owner.confirmedExport("original", proof))
        assertNull(owner.confirmedExport("other", proof))
        assertTrue(owner.apply(owner.preview(document)))
        assertNull(owner.confirmedExport("original", proof))
    }

    @Test
    fun malformedTemplateFailsWithoutWritingOrReplacingExistingData() {
        val owner = store()
        assertTrue(owner.apply(owner.preview(document)))
        val before = prefs.all
        val invalid = JSONObject(document).put("templates", "invalid").toString()
        assertTrue(runCatching { owner.preview(invalid) }.isFailure)
        assertEquals(before, prefs.all)
    }

    @Test
    fun anotherWindowCanWinDuringPreparationWithoutLosingItsTemplateOrApplyingOtherFields() {
        val captured = CountDownLatch(1)
        val release = CountDownLatch(1)
        val intercept = AtomicBoolean(false)
        val shared =
            object : SharedPreferences by prefs {
                override fun getString(
                    key: String?,
                    defValue: String?,
                ): String? {
                    val value = prefs.getString(key, defValue)
                    if (key?.endsWith("promptLibrary") == true && intercept.compareAndSet(true, false)) {
                        captured.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    return value
                }
            }
        val editor = BotProfilePreferences(shared, "fixture")
        val importer =
            PersonalSettingsStore(
                BotProfilePreferences(shared, "fixture"),
                TranscriptDisplaySettings(shared),
                HermesThemePreferences(shared),
            )
        val choice = RunningInput.entries.first { it != editor.runningInput() }
        val plan = importer.preview(JSONObject(document).put("runningInput", choice.name).toString())
        val other = listOf(SavedPrompt("B", listOf(PromptBlock(body = "other window"))))
        val worker = Executors.newSingleThreadExecutor()
        try {
            intercept.set(true)
            val attempt = worker.submit<Boolean> { importer.apply(plan) }
            assertTrue(captured.await(5, TimeUnit.SECONDS))
            assertTrue(editor.saveLibrary(other, expected = emptyList()))
            release.countDown()
            assertFalse(attempt.get(5, TimeUnit.SECONDS))
            assertEquals(plan.before.copy(templates = other), store().snapshot())
        } finally {
            release.countDown()
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun staleEditorCannotReplaceImportedRowsAndRetryUsesTheRefreshedLibrary() {
        val editor = BotProfilePreferences(prefs, "fixture")
        val displayed = editor.promptLibrary()
        val owner = store()
        assertTrue(owner.apply(owner.preview(document)))
        val draft = SavedPrompt("B", listOf(PromptBlock(body = "keep me")))
        assertFalse(editor.saveLibrary(displayed + draft, expected = displayed))
        val refreshed = editor.promptLibrary()
        assertEquals(listOf("A"), refreshed.map { it.name })
        assertTrue(editor.saveLibrary(refreshed + draft, expected = refreshed))
        assertEquals(listOf("A", "B"), store().snapshot().templates.map { it.name })
    }

    @Test
    fun inputModeChangeInAnotherWindowInvalidatesThePlanEvenWithCachedUiState() {
        val importer = store()
        val plan = importer.preview(document)
        val editor = BotProfilePreferences(prefs, "fixture")
        val next = RunningInput.entries.first { it != plan.before.runningInput }
        editor.setRunningInput(next)
        assertFalse(importer.apply(plan))
        assertEquals(plan.before.copy(runningInput = next), store().snapshot())
    }
}
