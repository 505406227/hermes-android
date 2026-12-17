package app.hermes.android

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserNoticeTest {
    @Test fun sharingProblemsNeverEchoPluginOrNetworkDetails() {
        assertEquals(SharingAvailability.Denied, sharingAvailabilityFailure(ApiException("secret", 403)))
        assertEquals(SharingAvailability.NotSupported, sharingAvailabilityFailure(ApiException("secret", 404)))
        assertEquals(SharingAvailability.NotSupported, sharingAvailabilityFailure(MobileSetupProblem("secret")))
        assertEquals(SharingAvailability.Offline, sharingAvailabilityFailure(IllegalStateException("secret")))
        assertTrue(SharingAvailability.entries.none { "secret" in it.problem.orEmpty() })
    }

    @Test fun onlyPreviewsWithChangingValuesOfferRefresh() {
        val static = PhonePrompts(firstTurn = "固定", everyTurn = "固定")
        assertFalse(PhonePreview.FULL_FIRST.canRefresh(static))
        assertFalse(PhonePreview.EVERY.canRefresh(static))
        assertTrue(PhonePreview.FULL_FIRST.canRefresh(static.copy(firstTurn = "{{时间}}")))
        assertFalse(PhonePreview.EVERY.canRefresh(static.copy(firstTurn = "{{时间}}")))
        assertTrue(PhonePreview.EVERY.canRefresh(static.copy(location = true)))
        assertFalse(PhonePreview.FIRST.canRefresh(static.copy(location = true)))
        assertFalse(PhonePreview.LOCATION.canRefresh(static.copy(location = true, everyEnabled = false)))
        assertTrue(PhonePreview.EVERY.canRefresh(static.copy(blocks = listOf(PromptBlock(body = "{{电量}}")))))
    }

    @Test fun variableInsertionReplacesPreciselyTheSelection() {
        val value = TextFieldValue("前删除后", TextRange(3, 1)).insertPromptValue("{{时间}}")
        assertEquals("前{{时间}}后", value.text)
        assertEquals(TextRange(7), value.selection)
    }

    @Test fun failedTranscriptionHasOneSafeInlineReasonAndKeepsRetry() = runBlocking {
        val fake = File("sample.m4a")
        val backend = object : VoiceAudioRecorderBackend {
            override fun startRecording() = Result.success(fake)
            override fun stopRecording() = fake
            override fun cancelAndDelete() = Unit
            override fun currentAmplitudeNormalized() = 0f
        }
        val states = mutableListOf<VoiceDictationState>()
        var transcript = ""
        val recorder = VoiceDictationController(
            backend, deleteFile = {}, fileSizeBytes = { 42L },
            onStateChanged = { states.add(it) }, onAppendTranscriptToDraft = { transcript = it },
        )
        assertTrue(recorder.startRecording())
        assertFalse(recorder.stopAndTranscribe { VoiceTranscribeResult.Failed("ERR-437") })
        val failed = states.filterIsInstance<VoiceDictationState.Failed>().single()
        assertTrue(failed.canRetry)
        assertEquals("未能转成文字", failed.shortReason)
        assertTrue(recorder.retryFailed { VoiceTranscribeResult.Transcript("重试成功") })
        assertEquals("重试成功", transcript)
    }
}
