package app.hermes.android

import android.speech.tts.TextToSpeech
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class SystemSpeechTest {
    private val chinese = ListeningVoiceCandidate("standard", Locale.CHINA, false, true)
    private val english = chinese.copy(name = "en", locale = Locale.US)
    private val network = chinese.copy(name = "remote", isNetworkRequired = true)
    private val pin = VoiceChoice.Installed("preferred", "standard", "zh-CN")

    private class Engine(vararg val voices: ListeningVoiceCandidate) : SystemVoiceClient {
        override var engine: String? = "preferred"
        var actual: ListeningVoiceCandidate? = null
        var languageVoice: ListeningVoiceCandidate? = null
        var loadedVoices = emptyList<ListeningVoiceCandidate>()
        val loadedLanguages = mutableListOf<Locale>()
        var status: Int? = TextToSpeech.LANG_NOT_SUPPORTED
        var setStatus: Int? = TextToSpeech.LANG_COUNTRY_AVAILABLE
        var embedded = false
        var silentSwap: ListeningVoiceCandidate? = null
        var loaded = false
        val selected = mutableListOf<String>()
        override fun current() = actual
        override fun choices() = voices.toList() + listOfNotNull(actual) + if (loaded) loadedVoices else emptyList()
        override fun select(voice: ListeningVoiceCandidate): Boolean {
            selected += voice.name
            actual = silentSwap ?: voice
            return true
        }
        override fun availability(language: Locale) = status
        override fun useLanguage(language: Locale): Int? {
            loaded = true
            loadedLanguages += language
            actual = languageVoice
            return setStatus
        }
        override fun embeddedOnly(language: Locale) = embedded
    }

    private fun Engine.match(online: Boolean = false, connected: Boolean = true, pinned: VoiceChoice.Installed? = null) =
        matchSystemSpeech(this, Locale.CHINA, pinned, online, connected)
    private fun SpeechMatch.reason() = (this as SpeechMatch.Unavailable).reason

    @Test
    fun preferredEngineWithLazyCatalogLoadsChineseBeforeGivingUp() {
        val client = Engine(english).apply {
            status = TextToSpeech.LANG_AVAILABLE
            languageVoice = chinese
            actual = english
        }
        assertEquals(SpeechMatch.Ready(), client.match())
        assertTrue(client.loaded)
        assertEquals(chinese, client.actual)
        assertEquals(SpeechMatch.Ready(), client.match())
        assertTrue(client.selected.isEmpty())
    }

    @Test
    fun pinnedVoiceLoadsItsOwnLocaleThenUsesOnlyTheExactOfflineVoice() {
        val lazy = Engine(english).apply {
            actual = english
            status = TextToSpeech.LANG_AVAILABLE
            languageVoice = chinese
        }
        assertEquals(SpeechMatch.Ready(), lazy.match(pinned = pin))
        assertEquals(listOf(Locale.CHINA), lazy.loadedLanguages)
        assertEquals(SpeechMatch.Ready(), lazy.match(pinned = pin))
        assertEquals(1, lazy.loadedLanguages.size)
        assertTrue(lazy.selected.isEmpty())

        val other = chinese.copy(locale = Locale.TAIWAN)
        val delayed = Engine().apply {
            status = TextToSpeech.LANG_AVAILABLE
            languageVoice = network
            loadedVoices = listOf(chinese, other)
        }
        assertEquals(SpeechMatch.Ready(), delayed.match(pinned = pin.copy(localeTag = "zh-TW")))
        assertEquals(listOf(Locale.TAIWAN), delayed.loadedLanguages)
        assertEquals(other, delayed.actual)
    }

    @Test
    fun loadingDoesNotAuthorizeSubstitutionAnOnlineVoiceOrAnEngineChange() {
        for (voice in listOf(network.copy(name = pin.name), chinese.copy(installed = false), chinese.copy(name = "other"))) {
            val lazy = Engine().apply {
                status = TextToSpeech.LANG_AVAILABLE
                languageVoice = voice
            }
            assertTrue(lazy.match(pinned = pin, online = true) is SpeechMatch.Unavailable)
            assertTrue(lazy.selected.isEmpty())
        }
        val changed = Engine().apply {
            engine = "other"
            status = TextToSpeech.LANG_AVAILABLE
            languageVoice = chinese
        }
        assertTrue(changed.match(pinned = pin) is SpeechMatch.Unavailable)
        assertFalse(changed.loaded)
        val swapped = Engine().apply {
            status = TextToSpeech.LANG_AVAILABLE
            loadedVoices = listOf(chinese)
            silentSwap = network
        }
        assertTrue(swapped.match(pinned = pin, online = true) is SpeechMatch.Unavailable)
    }

    @Test
    fun pausingWhileStartingCancelsTheOldWaitAndResumingGetsItsOwnDeadline() = runTest {
        val timeout = SpeechCallbackTimeout(this)
        var failures = 0
        timeout.watch(15_000L, { true }) { failures++ }
        advanceTimeBy(2_000L)
        timeout.cancel()
        advanceTimeBy(20_000L)
        assertEquals(0, failures)
        timeout.watch(15_000L, { true }) { failures++ }
        advanceTimeBy(15_000L)
        runCurrent()
        assertEquals(1, failures)
    }

    @Test
    fun speechStartReplacesStartupTimerAndOldParagraphsCannotFailNewSpeech() = runTest {
        val timeout = SpeechCallbackTimeout(this)
        var revision = 1
        var failures = 0
        timeout.watch(30_000L, { revision == 1 }) { failures++ }
        advanceTimeBy(1_000L)
        val duration = speechPlaybackTimeoutMs(800, 5)
        assertTrue(duration > speechPlaybackTimeoutMs(800, 10))
        assertTrue(speechPlaybackTimeoutMs(800, 10) > speechPlaybackTimeoutMs(800, 20))
        assertTrue(speechPlaybackTimeoutMs(800, 10) > speechPlaybackTimeoutMs(8, 10))
        timeout.watch(duration, { revision == 1 }) { failures++ }
        advanceTimeBy(30_000L)
        assertEquals(0, failures)
        revision++
        advanceTimeBy(duration)
        assertEquals(0, failures)
        timeout.watch(30_000L, { revision == 2 }) { failures++ }
        advanceTimeBy(30_001L)
        assertEquals(1, failures)
        timeout.watch(30_000L, { true }) { failures++ }
        timeout.cancel()
        advanceTimeBy(30_001L)
        assertEquals(1, failures)
    }

    @Test
    fun noVoiceListIsNotEvidenceOfMissingVoiceData() {
        val engine = Engine().apply {
            status = TextToSpeech.LANG_AVAILABLE
            setStatus = TextToSpeech.LANG_NOT_SUPPORTED
        }
        assertTrue(engine.match().reason().contains("无法确认"))
        assertFalse(engine.match().reason().contains("安装"))
        assertTrue(engine.match(online = true) is SpeechMatch.Unavailable)
        engine.setStatus = TextToSpeech.LANG_AVAILABLE
        assertTrue(engine.match() is SpeechMatch.Unavailable)
        assertTrue(engine.match(online = true, connected = false) is SpeechMatch.Unavailable)
        assertEquals(SpeechMatch.Ready(), engine.match(online = true))
        engine.embedded = true
        assertEquals(SpeechMatch.Ready(embedded = true), engine.match())
    }

    @Test
    fun languageAliasesDoNotCrossLanguages() {
        for (tag in listOf("zh-Hans-CN", "zho", "cmn-CN", "chi")) {
            val client = Engine(chinese.copy(locale = Locale.forLanguageTag(tag)))
            assertEquals(tag, SpeechMatch.Ready(), client.match())
        }
        val client = Engine(english)
        assertTrue(client.match().reason().contains("不支持中文"))
        assertTrue(client.selected.isEmpty())
        client.status = TextToSpeech.LANG_AVAILABLE
        client.languageVoice = english
        assertTrue(client.match(online = true) is SpeechMatch.Unavailable)
    }

    @Test
    fun networkVoicesRequireBothConsentAndConnectionAndNeverOverrideOffline() {
        val engine = Engine(network)
        assertTrue(engine.match().reason().contains("需要联网"))
        assertTrue(engine.match(online = true, connected = false).reason().contains("连接网络"))
        assertTrue(engine.selected.isEmpty())
        assertEquals(SpeechMatch.Ready(), engine.match(online = true))
        assertEquals(listOf("remote"), engine.selected)
        val both = Engine(network, chinese).apply { actual = network }
        assertEquals(SpeechMatch.Ready(), both.match(online = true))
        assertEquals(chinese, both.actual)
        assertTrue(Engine(chinese).apply { silentSwap = network }.match() is SpeechMatch.Unavailable)
    }

    @Test
    fun explicitChoiceIsNotSubstitutedAndStillRequiresACompatibleEngine() {
        val client = Engine(chinese)
        assertEquals(SpeechMatch.Ready(), client.match(pinned = pin))
        client.engine = "other"
        assertTrue(client.match(online = true, pinned = pin) is SpeechMatch.Unavailable)
        val swap = Engine(chinese).apply { silentSwap = network }
        assertTrue(swap.match(online = true, pinned = pin) is SpeechMatch.Unavailable)
    }

    @Test
    fun onlyMissingDataSuggestsDownload() {
        assertTrue(Engine(chinese.copy(installed = false)).match().reason().contains("下载"))
        val missing = Engine().apply { status = TextToSpeech.LANG_MISSING_DATA }
        assertTrue(missing.match().reason().contains("下载"))
        for (status in listOf(null, TextToSpeech.LANG_NOT_SUPPORTED)) {
            val message = Engine().also { it.status = status }.match().reason()
            assertFalse(message.contains("下载"))
            assertFalse(message.contains("下方"))
        }
    }
}
