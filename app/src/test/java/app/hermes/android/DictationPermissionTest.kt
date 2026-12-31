package app.hermes.android

import android.Manifest
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DictationPermissionTest {
    @Test
    fun firstTapExplainsServerUploadAndLetsLocalDictationRequestAccess() {
        val first = classifyRuntimePermissionState(granted = false, shouldShowRationale = false, previouslyRequested = false)
        assertEquals(DictationPermissionStep.Explain, dictationPermissionOnTap(first, needsDisclosure = true))
        assertEquals(DictationPermissionStep.Request, dictationPermissionOnTap(first, needsDisclosure = false))
    }

    @Test
    fun ordinaryDenialWaitsForAnotherTapAndExplainsTheRequest() {
        val denied = classifyRuntimePermissionState(granted = false, shouldShowRationale = true, previouslyRequested = true)
        assertEquals(DictationPermissionStep.KeepTyping, dictationPermissionOnReturn(denied, false, currentRequest = true))
        for (disclosure in listOf(false, true)) {
            assertEquals(DictationPermissionStep.Explain, dictationPermissionOnTap(denied, disclosure))
        }
    }

    @Test
    fun blockedPromptOffersAppSettingsOnlyAfterAnotherTap() {
        val denied = classifyRuntimePermissionState(granted = false, shouldShowRationale = false, previouslyRequested = true)
        assertEquals(DictationPermissionStep.KeepTyping, dictationPermissionOnReturn(denied, false, currentRequest = true))
        for (disclosure in listOf(false, true)) {
            assertEquals(DictationPermissionStep.Settings, dictationPermissionOnTap(denied, disclosure))
        }
        val plan = SystemPermissionRouter.planIntents("app.example", SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS))
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, plan.candidates.first().action)
        assertEquals("package:app.example", plan.candidates.first().dataUri)
    }

    @Test
    fun settingsReturnNeverRequestsRecordsOrSends() {
        for (state in RuntimePermissionState.entries) {
            val expected =
                if (state == RuntimePermissionState.GRANTED) DictationPermissionStep.Ready else DictationPermissionStep.KeepTyping
            assertEquals(expected, dictationPermissionOnReturn(state))
        }
        assertEquals(DictationPermissionStep.Record, dictationPermissionOnTap(RuntimePermissionState.GRANTED, needsDisclosure = true))
    }

    @Test
    fun staleOrDismissedResultsCannotStartEvenWhenAccessChangedElsewhere() {
        for (result in listOf(null, false, true)) {
            assertNotEquals(DictationPermissionStep.Record, dictationPermissionOnReturn(RuntimePermissionState.GRANTED, result))
        }
        for (result in listOf(null, false)) {
            assertNotEquals(
                DictationPermissionStep.Record,
                dictationPermissionOnReturn(RuntimePermissionState.GRANTED, result, currentRequest = true),
            )
        }
        assertEquals(
            DictationPermissionStep.KeepTyping,
            dictationPermissionOnReturn(RuntimePermissionState.DENIED_RETRYABLE, true, currentRequest = true),
        )
        assertEquals(
            DictationPermissionStep.Record,
            dictationPermissionOnReturn(RuntimePermissionState.GRANTED, true, currentRequest = true),
        )
    }

    @Test
    fun liveVoiceRequiresTheOriginalChatAndAccountAndConsumesEachResultOnce() {
        val owner = LiveVoiceOwnerScope("https://example.test", "alice", 2L, "home")
        val granted = RuntimePermissionState.GRANTED
        val candidates =
            listOf(
                null to "chat",
                owner.copy(profile = "other") to "chat",
                owner.copy(accountKey = "bob") to "chat",
                owner.copy(authGeneration = 3L) to "chat",
                owner.copy(serverOrigin = "https://other.test") to "chat",
                owner to "other",
                owner to null,
            )
        for ((current, chat) in candidates) {
            val pending = LiveVoiceMicRequest(owner, "chat", "start")
            assertNull(pending.take(current, chat, true, granted))
            assertNull(pending.take(owner, "chat", true, granted))
        }
        for (result in listOf(null, false)) {
            val pending = LiveVoiceMicRequest(owner, "chat", "start")
            assertNull(pending.take(owner, "chat", result, granted))
            assertNull(pending.take(owner, "chat", true, granted))
        }
        val revoked = LiveVoiceMicRequest(owner, "chat", "start")
        assertNull(revoked.take(owner, "chat", true, RuntimePermissionState.DENIED_RETRYABLE))
        val confirmed = LiveVoiceMicRequest(owner, "chat", "start")
        assertEquals("start", confirmed.take(owner, "chat", true, granted))
        assertNull(confirmed.take(owner, "chat", true, granted))
    }

    @Test
    fun blockedMicrophoneDoesNotStopOtherSelectedPermissions() {
        val mic = Manifest.permission.RECORD_AUDIO
        val notifications = Manifest.permission.POST_NOTIFICATIONS
        val selected = listOf(mic, notifications)
        for (state in RuntimePermissionState.entries) {
            val ask = state == RuntimePermissionState.NOT_REQUESTED || state == RuntimePermissionState.DENIED_RETRYABLE
            assertEquals(if (ask) selected else listOf(notifications), requestableRuntimePermissions(selected, state))
            assertEquals(if (ask) listOf(mic) else emptyList(), requestableRuntimePermissions(listOf(mic), state))
        }
    }
}
