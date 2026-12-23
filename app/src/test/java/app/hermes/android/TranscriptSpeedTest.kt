package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class TranscriptSpeedTest {
    @Test
    fun pausedPlaybackNeverStartsAndSuccessRequiresDecoderReadback() {
        val pending = confirmTranscriptSpeed(1.25f, false, { fail("started playback") }, { error("not prepared") })
        assertEquals(TranscriptSpeedResult.Pending(1.25f), pending)
        var decoder = 1f
        val speeds = generateSequence(1f, ::nextTranscriptSpeed).drop(1).take(5).toList()
        assertEquals(listOf(1.25f, 1.5f, 2f, 0.75f, 1f), speeds)
        for (value in speeds) {
            assertEquals(
                TranscriptSpeedResult.Applied(value),
                confirmTranscriptSpeed(value, true, { decoder = it }, { decoder }),
            )
        }
    }

    @Test
    fun decoderRejectsClampsOrCannotReportSpeed() {
        assertEquals(
            TranscriptSpeedResult.Unsupported(1f),
            confirmTranscriptSpeed(1.5f, true, { throw IllegalArgumentException() }, { 1f }),
        )
        var decoder = 1f
        assertEquals(
            TranscriptSpeedResult.Unsupported(1.25f),
            confirmTranscriptSpeed(2f, true, { decoder = 1.25f }, { decoder }),
        )
        assertEquals(TranscriptSpeedResult.Unsupported(null), confirmTranscriptSpeed(2f, true, {}, { Float.NaN }))
        assertEquals(TranscriptSpeedResult.Unsupported(null), confirmTranscriptSpeed(2f, true, {}, { error("decoder") }))
    }
}
