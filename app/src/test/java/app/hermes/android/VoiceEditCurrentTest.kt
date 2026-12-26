package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VoiceEditCurrentTest {
    private val voice = VoiceChoice.Installed("local", "sample", "zh-CN")

    @Test
    fun changingVoiceWhileImportCommitsKeepsBothImportedFieldsAndRunsOnce() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val previous = AccountVoices(VoiceOverrides(rate = 9, skipCode = true))
        assertTrue(previous.save(prefs, null))
        val worker = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        var calls = 0
        try {
            val edit =
                synchronized(prefs) {
                    val pending =
                        worker.submit<AccountVoices?> {
                            started.countDown()
                            previous.editCurrent(prefs, null, { true }) {
                                assertTrue(Thread.holdsLock(prefs))
                                assertEquals(16, it.rate)
                                calls++
                                it.copy(voice = voice)
                            }
                        }
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    val changes = PreferenceChanges()
                    PortableSpeech(16, false).stage(changes, prefs)
                    assertTrue(changes.save())
                    pending
                }
            val expected = AccountVoices(VoiceOverrides(rate = 16, skipCode = false, voice = voice))
            assertEquals(expected, edit.get(5, TimeUnit.SECONDS))
            assertEquals(expected, AccountVoices.read(prefs))
            assertEquals(1, calls)
        } finally {
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun editingOneFieldDoesNotRestoreOnlineSettingsOrOverrideBots() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val disk = AccountVoices(VoiceOverrides(rate = 14, skipCode = false, engine = ListeningTtsEngineMode.SERVER_TTS, sendFinal = true))
        assertTrue(disk.save(prefs, null))
        val current = AccountVoices(VoiceOverrides(voice = voice))
        val edited = current.editCurrent(prefs, null, { true }) { it.copy(skipCode = true) }
        val expected = AccountVoices(VoiceOverrides(rate = 14, skipCode = true, voice = voice))
        assertEquals(expected, edited)
        assertEquals(expected, AccountVoices.read(prefs))
        val bot = expected.editCurrent(prefs, "alpha", { true }) { it.copy(rate = 8) }
        assertEquals(expected.updated("alpha", VoiceOverrides(rate = 8)), bot)
        assertEquals(bot, AccountVoices.read(prefs))
    }

    @Test
    fun failedSaveRestoresImportedValuesAndReturnsNoStateToPublish() {
        var fail = false
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { !fail }
        val saved = AccountVoices(VoiceOverrides(rate = 15, skipCode = false))
        assertTrue(saved.save(prefs, null))
        fail = true
        assertNull(AccountVoices().editCurrent(prefs, null, { true }) { it.copy(voice = voice) })
        assertEquals(saved, AccountVoices.read(prefs))
    }

    @Test
    fun revokedOwnerAndInvalidValuesCannotWrite() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val previous = AccountVoices()
        var current = true
        val ignored =
            previous.editCurrent(prefs, null, { current }) {
                current = false
                it.copy(engine = ListeningTtsEngineMode.SERVER_TTS)
            }
        assertNull(ignored)
        assertNull(previous.editCurrent(prefs, null, { current }) { error("Expired edit") })
        assertNull(previous.editCurrent(prefs, null, { true }) { it.copy(rate = 21) })
        assertTrue(prefs.all.isEmpty())
    }
}
