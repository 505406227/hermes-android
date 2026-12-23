package app.hermes.android

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerViewportTest {
    @Test
    fun keyboardCannotRemoveTheModelAnchorOrExceedTheRemainingWindow() {
        for (height in listOf(150, 239, 319, 419)) {
            val open = composerViewport(height.dp, 46.dp, 0.dp, true, true, false, modelPickerOpen = true)
            assertEquals(false, open.inline)
            assertEquals(true, open.height <= height.dp)
            assertEquals(true, composerViewport(height.dp, 46.dp, 0.dp, true, true, false).inline)
        }
    }

    @Test fun aShortWindowReservesRoomForTheInputAndAQuestionAtDoubleTypeSize() {
        for (height in listOf(180, 220, 260, 320, 360, 410)) {
            val viewport =
                composerViewport(
                    height.dp,
                    46.dp,
                    0.dp,
                    needsAnswer = true,
                    compact = false,
                    recording = false,
                )
            assertTrue(viewport.inline)
            assertTrue(height.dp - viewport.height >= 68.dp)
            assertTrue(viewport.height >= 104.dp)
            assertTrue(viewport.lines in 1..2)
        }
    }

    @Test fun openingThePickerCannotLeaveTheActionOrTheLastControlBelowTheWindow() {
        val viewport =
            composerViewport(
                320.dp,
                46.dp,
                250.dp,
                needsAnswer = true,
                compact = true,
                recording = false,
            )
        assertTrue(viewport.dockLimit < 250.dp)
        assertTrue(viewport.dockLimit + 56.dp + 48.dp <= viewport.height)
        assertTrue(320.dp - viewport.height >= 96.dp)
        assertEquals(1, viewport.lines)
    }

    @Test fun aFullHeightReaderCanStillUseSixLinesAndAnUnboundedHostCannotBreakNestedLists() {
        val viewport = composerViewport(Dp.Infinity, 23.dp, 0.dp, false, false, false)
        assertEquals(6, viewport.lines)
        assertFalse(viewport.inline)
        assertTrue(viewport.height < Dp.Infinity)
        assertEquals(0.dp, composerViewport(0.dp, 23.dp, 0.dp, true, true, false).height)
    }

    @Test fun standard390dpLightPhoneKeepsParameterStripInlineAcrossLoadingAndRunningStates() {
        for (availableWidthPx in listOf(166, 200, 222, 230, 254, 270)) {
            for (hasChoices in listOf(false, true)) {
                assertFalse(
                    shouldStackComposerChoices(
                        inline = false,
                        hasChoices = hasChoices,
                        availableWidthPx = availableWidthPx,
                        minInlineWidthPx = 150,
                        hasBoundedHeight = true,
                        remainingHeightPx = 320,
                        minStackRoomPx = 100,
                    ),
                )
            }
        }
    }

    @Test fun narrowWindowAtDoubleTypeSizeStacksOnlyWhenDraftAndDetailsStillHaveRoom() {
        assertTrue(
            shouldStackComposerChoices(
                inline = false,
                hasChoices = true,
                availableWidthPx = 184,
                minInlineWidthPx = 300,
                hasBoundedHeight = true,
                remainingHeightPx = 146,
                minStackRoomPx = 124,
            ),
        )
        assertFalse(
            shouldStackComposerChoices(
                inline = false,
                hasChoices = true,
                availableWidthPx = 184,
                minInlineWidthPx = 300,
                hasBoundedHeight = true,
                remainingHeightPx = 88,
                minStackRoomPx = 124,
            ),
        )
        assertFalse(
            shouldStackComposerChoices(
                inline = true,
                hasChoices = true,
                availableWidthPx = 184,
                minInlineWidthPx = 300,
                hasBoundedHeight = false,
                remainingHeightPx = Int.MAX_VALUE,
                minStackRoomPx = 124,
            ),
        )
    }
}
