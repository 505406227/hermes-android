package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class GuideNoticeTest {
    @Test
    fun onlyChangesInVisibleStatusIssueNewControls() {
        val state = GuideNoticeTickets()
        val ready = requireNotNull(state.change(paused = false, watching = false, active = false))
        assertEquals(GuideNoticeStatus.Ready, ready.status)
        assertNull(state.change(paused = false, watching = false, active = true))
        val watching = requireNotNull(state.change(paused = false, watching = true, active = false))
        assertEquals(GuideNoticeStatus.Watching, watching.status)
        assertNull(state.change(paused = false, watching = true, active = false))
        val operating = requireNotNull(state.change(paused = false, watching = true, active = true))
        assertEquals(GuideNoticeStatus.Operating, operating.status)
        assertEquals(GuideNoticeCommand.Pause, operating.primary)
        val paused = requireNotNull(state.change(paused = true, watching = true, active = true))
        assertEquals(GuideNoticeStatus.Paused, paused.status)
        assertEquals(GuideNoticeCommand.Resume, paused.primary)
        assertNull(state.change(paused = true, watching = false, active = false))
    }

    @Test
    fun wrongCommandOrTokenCannotUseOrInvalidateTheRealButtons() {
        val state = GuideNoticeTickets()
        val ticket = requireNotNull(state.change(false, true, false))
        assertNull(state.consume(null, GuideNoticeCommand.Pause.name))
        assertNull(state.consume("invalid", GuideNoticeCommand.Stop.name))
        assertNull(state.consume(ticket.id, null))
        assertNull(state.consume(ticket.id, "unexpected"))
        assertNull(state.consume(ticket.id, GuideNoticeCommand.Resume.name))
        assertEquals(GuideNoticeCommand.Pause, state.consume(ticket.id, GuideNoticeCommand.Pause.name))
        assertNull(state.consume(ticket.id, GuideNoticeCommand.Pause.name))
        assertNull(state.consume(ticket.id, GuideNoticeCommand.Stop.name))
    }

    @Test
    fun oldPendingButtonsAreRejectedAfterPauseResumeAndClose() {
        val state = GuideNoticeTickets()
        val first = requireNotNull(state.change(false, true, true))
        val paused = requireNotNull(state.change(true, false, false))
        assertNull(state.consume(first.id, GuideNoticeCommand.Stop.name))
        assertNull(state.consume(paused.id, GuideNoticeCommand.Pause.name))
        assertEquals(GuideNoticeCommand.Resume, state.consume(paused.id, GuideNoticeCommand.Resume.name))
        val next = requireNotNull(state.change(false, true, true))
        assertNotEquals(first.id, next.id)
        assertNull(state.consume(first.id, GuideNoticeCommand.Pause.name))
        state.close()
        state.close()
        assertNull(state.consume(next.id, GuideNoticeCommand.Stop.name))
        assertNull(state.change(false, true, true))
    }

    @Test
    fun anotherSessionCannotConsumeThePreviousSessionsStopButton() {
        val previous = GuideNoticeTickets()
        previous.change(false, false, false)
        val stale = previous.stopId
        previous.close()
        assertNull(previous.consume(stale, GuideNoticeCommand.Stop.name))
        val state = GuideNoticeTickets()
        val current = requireNotNull(state.change(false, false, false))
        assertNotEquals(stale, state.stopId)
        assertNull(state.consume(stale, GuideNoticeCommand.Stop.name))
        assertNull(state.consume(current.id, GuideNoticeCommand.Stop.name))
        assertEquals(GuideNoticeCommand.Stop, state.consume(state.stopId, GuideNoticeCommand.Stop.name))
        assertNull(state.consume(current.id, GuideNoticeCommand.Pause.name))
    }

    @Test
    fun openingTheShadeAndLosingNotificationAccessCannotRevokeEnd() {
        val state = GuideNoticeTickets()
        val working = requireNotNull(state.change(false, true, true))
        val end = state.stopId
        val shade = requireNotNull(state.change(false, false, false))
        assertEquals(GuideNoticeStatus.Ready, shade.status)
        assertEquals(end, state.stopId)
        assertNull(state.consume(working.id, GuideNoticeCommand.Pause.name))
        assertNull(state.consume(end, GuideNoticeCommand.Pause.name))
        assertNull(state.consume(shade.id, GuideNoticeCommand.Pause.name) { false })
        val result = state.consume(end, GuideNoticeCommand.Stop.name) { error("End does not need notification access") }
        assertEquals(GuideNoticeCommand.Stop, result)
        assertNull(state.consume(end, GuideNoticeCommand.Stop.name))
        assertNull(state.change(false, true, true))
    }

    @Test
    fun endSurvivesTransitionsEvenWhileAPrimaryCommandIsInFlight() {
        val state = GuideNoticeTickets()
        val watching = requireNotNull(state.change(false, true, false))
        val end = state.stopId
        assertEquals(GuideNoticeCommand.Pause, state.consume(watching.id, GuideNoticeCommand.Pause.name))
        val paused = requireNotNull(state.change(true, false, false))
        assertNull(state.consume(paused.id, GuideNoticeCommand.Resume.name) { false })
        assertEquals(GuideNoticeCommand.Resume, state.consume(paused.id, GuideNoticeCommand.Resume.name))
        assertEquals(GuideNoticeCommand.Stop, state.consume(end, GuideNoticeCommand.Stop.name))
        assertNull(state.change(false, true, false))
    }

    @Test
    fun pauseReasonUpdatesResumeTicketAndClearsWhenResumed() {
        val state = GuideNoticeTickets()
        val watching = requireNotNull(state.change(paused = false, watching = true, active = false))
        val end = state.stopId
        val touched =
            requireNotNull(
                state.change(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.UserTouch),
            )
        assertEquals(GuideNoticeStatus.Paused, touched.status)
        assertEquals(GuidePauseReason.UserTouch, touched.pauseReason)
        assertEquals(GuideNoticeCommand.Resume, touched.primary)
        assertNull(
            state.change(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.UserTouch),
        )
        val cancelled =
            requireNotNull(
                state.change(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.GestureCancelled),
            )
        assertNotEquals(touched.id, cancelled.id)
        assertEquals(GuidePauseReason.GestureCancelled, cancelled.pauseReason)
        assertNull(state.consume(touched.id, GuideNoticeCommand.Resume.name))
        assertNull(state.consume(watching.id, GuideNoticeCommand.Pause.name))
        assertEquals(GuideNoticeCommand.Resume, state.consume(cancelled.id, GuideNoticeCommand.Resume.name))
        val ready =
            requireNotNull(
                state.change(paused = false, watching = false, active = false, pauseReason = GuidePauseReason.UserTouch),
            )
        assertNull(ready.pauseReason)
        assertEquals(GuideNoticeCommand.Stop, state.consume(end, GuideNoticeCommand.Stop.name))
    }

    @Test
    fun localeRefreshWhilePausedPreservesReasonAndInvalidatesOldTicket() {
        val state = GuideNoticeTickets()
        val end = state.stopId
        val initial =
            requireNotNull(
                state.change(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.UserTouch),
            )
        assertNull(
            state.change(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.UserTouch),
        )
        val refreshed =
            requireNotNull(
                state.change(
                    paused = true,
                    watching = false,
                    active = false,
                    pauseReason = GuidePauseReason.UserTouch,
                    forceRefresh = true,
                ),
            )
        assertNotEquals(initial.id, refreshed.id)
        assertEquals(GuideNoticeStatus.Paused, refreshed.status)
        assertEquals(GuidePauseReason.UserTouch, refreshed.pauseReason)
        assertEquals(GuideNoticeCommand.Resume, refreshed.primary)
        assertNull(state.consume(initial.id, GuideNoticeCommand.Resume.name))
        assertEquals(GuideNoticeCommand.Resume, state.consume(refreshed.id, GuideNoticeCommand.Resume.name))
        assertEquals(GuideNoticeCommand.Stop, state.consume(end, GuideNoticeCommand.Stop.name))
        state.close()
        assertNull(
            state.change(
                paused = true,
                watching = false,
                active = false,
                pauseReason = GuidePauseReason.UserTouch,
                forceRefresh = true,
            ),
        )
    }

    @Test
    fun allGuideNoticeAndPauseReasonKeysExistInXmlAcrossCoreLocales() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res")).firstOrNull(File::isDirectory)
                ?: error("Could not locate app/src/main/res")
        val locales =
            listOf(
                "values" to HermesLocale.EN,
                "values-en" to HermesLocale.EN,
                "values-b+zh+Hans" to HermesLocale.ZH_CN,
                "values-ar" to HermesLocale.AR,
                "values-ja" to HermesLocale.JA,
            )
        val keys =
            buildList {
                add(AppStringKey.GUIDE_NOTICE_CHANNEL_NAME)
                add(AppStringKey.PHONE_CONTROL_PAUSE)
                add(AppStringKey.PHONE_CONTROL_RESUME)
                add(AppStringKey.GUIDE_NOTICE_END)
                GuideNoticeStatus.entries.forEach { add(it.titleStringKey) }
                GuidePauseReason.entries.forEach { add(it.labelStringKey) }
            }.distinct()
        for ((folder, locale) in locales) {
            val file = File(resDir, "$folder/strings_parity.xml")
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            val map =
                buildMap {
                    for (i in 0 until nodes.length) {
                        val el = nodes.item(i) as Element
                        put(el.getAttribute("name"), el.textContent.orEmpty())
                    }
                }
            for (key in keys) {
                val xmlValue = map[key.resourceName]
                assertTrue("Missing ${key.resourceName} in $folder", !xmlValue.isNullOrBlank())
                assertEquals("$folder ${key.resourceName}", AppStrings.resolve(locale, key), xmlValue)
            }
        }
    }
}
