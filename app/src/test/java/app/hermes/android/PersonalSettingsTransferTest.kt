package app.hermes.android

import android.content.SharedPreferences
import app.hermes.android.designsystem.HermesThemeMode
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
    fun independentVoiceWriterRunsAfterTheEntireImport() {
        val firstCommit = CountDownLatch(1)
        val writerReady = CountDownLatch(1)
        val writes = mutableListOf<PortableSpeech>()
        lateinit var voice: SharedPreferences
        voice =
            ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                assertTrue(Thread.holdsLock(voice))
                writes.add(PortableSpeech.read(voice))
                true
            }
        val account =
            ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                assertTrue(Thread.holdsLock(voice))
                firstCommit.countDown()
                assertTrue(writerReady.await(5, TimeUnit.SECONDS))
                true
            }
        val importer =
            PersonalSettingsStore(
                BotProfilePreferences(account, "fixture"),
                TranscriptDisplaySettings(account),
                HermesThemePreferences(prefs),
                voice,
            )
        val plan = importer.preview(JSONObject(document).put("speechRateTenths", 14).put("skipCodeBlocks", false).toString())
        val worker = Executors.newSingleThreadExecutor()
        try {
            val direct =
                worker.submit<Boolean> {
                    check(firstCommit.await(5, TimeUnit.SECONDS))
                    val next = AccountVoices(defaults = VoiceOverrides(rate = 13, skipCode = true))
                    writerReady.countDown()
                    next.save(voice, null)
                }
            var checks = 0
            val saved =
                importer.apply(plan) {
                    if (++checks == 2) assertTrue(Thread.holdsLock(voice))
                    true
                }
            assertTrue(saved)
            assertEquals(2, checks)
            assertTrue(direct.get(5, TimeUnit.SECONDS))
            assertEquals(listOf(PortableSpeech(14, false), PortableSpeech(13, true)), writes)
            assertEquals(plan.after.copy(speech = PortableSpeech(13, true)), importer.snapshot())
        } finally {
            firstCommit.countDown()
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun voiceTransferChecksConsentBeforeAnyWriteAndKeepsTheLockDuringRollback() {
        val commits = mutableListOf<String>()
        lateinit var voice: SharedPreferences
        voice =
            ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                assertTrue(Thread.holdsLock(voice))
                commits.add("voice")
                commits.size != 2
            }
        val account =
            ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                assertTrue(Thread.holdsLock(voice))
                commits.add("account")
                true
            }
        val importer =
            PersonalSettingsStore(
                BotProfilePreferences(account, "fixture"),
                TranscriptDisplaySettings(account),
                HermesThemePreferences(prefs),
                voice,
            )
        val plan = importer.preview(JSONObject(document).put("speechRateTenths", 12).toString())
        var checks = 0
        assertFalse(importer.apply(plan) { ++checks == 1 })
        assertEquals(2, checks)
        assertTrue(commits.isEmpty())
        assertFalse(importer.apply(plan))
        assertEquals(listOf("account", "voice", "voice", "account"), commits)
        assertEquals(plan.before, importer.snapshot())
        assertTrue(account.all.isEmpty())
        assertTrue(voice.all.isEmpty())
    }

    @Test
    fun voiceAndOtherPreferencesMayShareTheSameFile() {
        val importer =
            PersonalSettingsStore(
                BotProfilePreferences(prefs, "fixture"),
                TranscriptDisplaySettings(prefs),
                HermesThemePreferences(prefs),
                prefs,
            )
        val plan = importer.preview(JSONObject(document).put("speechRateTenths", 13).toString())
        assertTrue(importer.apply(plan))
        assertEquals(plan.after, importer.snapshot())
    }

    @Test
    fun anotherDisplayInstanceInvalidatesReviewAndExportAndRetryAdvancesTheStoredRevision() {
        val owner = store()
        val raw = JSONObject(document).put("transcript", TranscriptDisplayMode.Expanded.name).toString()
        val plan = owner.preview(raw)
        val proof = exportProof("original", plan.before.export())
        val other = TranscriptDisplaySettings(prefs)
        other.select(TranscriptDisplayMode.Partial)
        val edited = prefs.all
        assertFalse(owner.apply(plan))
        assertNull(owner.confirmedExport("original", proof))
        assertEquals(edited, prefs.all)
        val updated = owner.preview(raw)
        assertEquals(TranscriptDisplayMode.Partial, updated.before.transcript)
        assertTrue(owner.apply(updated))
        val persisted = TranscriptDisplaySettings(prefs).choice
        assertEquals(TranscriptDisplayMode.Expanded, persisted.mode)
        assertEquals(other.choice.revision + 1, persisted.revision)
        assertEquals(updated.after, store().snapshot())
    }

    @Test
    fun separateThemeFileRejectsAStaleReviewWithoutRollingBackAnotherWindowsEdit() {
        val themes = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val owner =
            PersonalSettingsStore(
                BotProfilePreferences(prefs, "fixture"),
                TranscriptDisplaySettings(prefs),
                HermesThemePreferences(themes),
            )
        val next = owner.snapshot().appearance.copy(themeMode = HermesThemeMode.Dark)
        val raw = JSONObject(document).put("appearance", next.toManifestJson()).toString()
        val plan = owner.preview(raw)
        val proof = exportProof("original", plan.before.export())
        val other = HermesThemePreferences(themes)
        assertTrue(other.useAppearance(other.config.copy(themeMode = HermesThemeMode.Light)))
        val edited = themes.all
        val untouched = prefs.all
        assertFalse(owner.apply(plan))
        assertNull(owner.confirmedExport("original", proof))
        assertEquals(edited, themes.all)
        assertEquals(untouched, prefs.all)
        val retry = owner.preview(raw)
        assertEquals(HermesThemeMode.Light, retry.before.appearance.themeMode)
        prefs.edit().putString("unrelated", "keep").apply()
        themes.edit().putBoolean("unrelated", true).apply()
        var checks = 0
        assertFalse(owner.apply(retry) { ++checks == 1 })
        assertEquals(2, checks)
        assertEquals(retry.before, owner.snapshot())
        assertTrue(owner.apply(retry))
        assertEquals(HermesThemeMode.Dark, HermesThemePreferences(themes).config.themeMode)
        assertEquals(listOf("A"), owner.snapshot().templates.map { it.name })
        assertEquals("keep", prefs.getString("unrelated", null))
        assertTrue(themes.getBoolean("unrelated", false))
    }

    @Test
    fun latePublicationKeepsNewerThemeTranscriptAndMessageEdits() {
        val account = BotProfilePreferences(prefs, "fixture")
        val display = TranscriptDisplaySettings(prefs)
        val theme = HermesThemePreferences(prefs)
        val owner = PersonalSettingsStore(account, display, theme)
        val before = owner.snapshot()
        val requested = RunningInput.entries.first { it != before.runningInput }
        val raw =
            JSONObject(document)
                .put("transcript", TranscriptDisplayMode.Expanded.name)
                .put("runningInput", requested.name)
                .put("appearance", before.appearance.copy(themeMode = HermesThemeMode.Dark).toManifestJson())
        val publish = checkNotNull(owner.applyDeferred(owner.preview(raw.toString())))
        display.select(TranscriptDisplayMode.Partial)
        val latest = display.choice
        account.setRunningInput(before.runningInput)
        assertTrue(theme.useAppearance(before.appearance.copy(themeMode = HermesThemeMode.Light)))
        val persisted = owner.snapshot()
        publish()
        assertEquals(latest, display.choice)
        assertEquals(persisted.appearance, theme.config)
        assertEquals(persisted.runningInput, account.runningInput())
        assertEquals(persisted, owner.snapshot())
    }

    @Test
    fun unchangedFilesAreObservedWithoutAnEmptyCommit() {
        val display = ChatReadingPositionStoreTest.InMemoryReadingPrefs { error("unexpected display write") }
        val theme = ChatReadingPositionStoreTest.InMemoryReadingPrefs { error("unexpected theme write") }
        val voices = ChatReadingPositionStoreTest.InMemoryReadingPrefs { error("unexpected voice write") }
        val owner =
            PersonalSettingsStore(
                BotProfilePreferences(prefs, "fixture"),
                TranscriptDisplaySettings(display),
                HermesThemePreferences(theme),
                voices,
            )
        var checks = 0
        val applied =
            owner.apply(owner.preview(document)) {
                if (++checks == 2) {
                    for (file in listOf(prefs, display, theme, voices)) assertTrue(Thread.holdsLock(file))
                }
                true
            }
        assertTrue(applied)
        assertEquals(2, checks)
        assertEquals(listOf("A"), owner.snapshot().templates.map { it.name })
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
