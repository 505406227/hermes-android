package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class AvatarSettingsTest {
    private val first = UUID.randomUUID().toString()
    private val last = UUID.randomUUID().toString()

    @Test
    fun workingIsTheOnlyDefaultAndMediaIsOptional() {
        val defaults = AvatarSettings()
        assertEquals(listOf("始终静止", "工作时播放", "始终播放"), AvatarPlayback.entries.map { it.label })
        assertEquals(AvatarPlayback.Working, defaults.playback)
        assertNull(defaults.idleImage)
        assertFalse(defaults.shouldPlay(working = true, visible = true, foreground = true, reduced = false))
        val still = defaults.copy(still = "$first.png", playback = AvatarPlayback.Always)
        assertFalse(still.shouldPlay(true, true, true, false))
    }

    @Test
    fun visibilityLifecycleAndAccessibilityOverrideEveryMode() {
        val values = listOf(false, true)
        for (mode in AvatarPlayback.entries) {
            val choice = AvatarSettings(motion = listOf("$first.gif"), playback = mode)
            for (working in values) {
                for (visible in values) {
                    for (foreground in values) {
                        for (reduced in values) {
                            val requested = mode == AvatarPlayback.Always || mode == AvatarPlayback.Working && working
                            assertEquals(
                                requested && foreground && visible && !reduced,
                                choice.shouldPlay(working, visible, foreground, reduced),
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun explicitStaticWinsThenTheFirstFrameThenTheDefault() {
        for (clip in listOf("$first.gif", "$first.webp")) {
            val choice = AvatarSettings(motion = listOf(clip))
            assertEquals("$first.png", choice.idleImage)
            assertEquals(setOf(clip, "$first.png"), choice.files)
            val both = choice.copy(still = "$last.png")
            assertEquals("$last.png", both.idleImage)
            assertEquals(both, AvatarSettings.decode(both.encode()))
            assertNull(choice.copy(motion = emptyList()).idleImage)
        }
        val slides = AvatarSettings(motion = listOf("$last.png", "$first.png"), playback = AvatarPlayback.Always)
        assertEquals("$last.png", slides.idleImage)
        assertTrue(slides.shouldPlay(false, true, true, false))
        assertEquals(slides, AvatarSettings.decode(slides.encode()))
        assertEquals(slides.motion.toSet(), slides.files)
    }

    @Test
    fun storedMediaNeverNamesAnArbitraryPathOrAnAmbiguousSequence() {
        assertNull(AvatarSettings.decode("broken"))
        assertNull(AvatarSettings.decode("""{"still":"../photo.png"}"""))
        assertThrows(IllegalArgumentException::class.java) { AvatarSettings(still = "../$first.png") }
        assertThrows(IllegalArgumentException::class.java) { AvatarSettings(motion = listOf("$first.png")) }
        assertThrows(IllegalArgumentException::class.java) { AvatarSettings(motion = listOf("$first.gif", "$last.png")) }
        assertThrows(IllegalArgumentException::class.java) {
            AvatarSettings(motion = List(MAX_AVATAR_SLIDES + 1) { "${UUID.randomUUID()}.png" })
        }
    }
}
