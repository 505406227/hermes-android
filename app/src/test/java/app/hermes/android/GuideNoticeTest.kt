package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun clearCurrentAllowsSameStateTicketWithoutClosingSession() {
        val state = GuideNoticeTickets()
        val end = state.stopId
        val first = requireNotNull(state.change(paused = false, watching = true, active = false))
        assertNull(state.change(paused = false, watching = true, active = false))
        state.clearCurrent()
        assertFalse(state.isClosed)
        assertNull(state.consume(first.id, GuideNoticeCommand.Pause.name))
        val retried = requireNotNull(state.change(paused = false, watching = true, active = false))
        assertNotEquals(first.id, retried.id)
        assertEquals(GuideNoticeCommand.Pause, state.consume(retried.id, GuideNoticeCommand.Pause.name))
        assertEquals(GuideNoticeCommand.Stop, state.consume(end, GuideNoticeCommand.Stop.name))
        assertTrue(state.isClosed)
    }

    @Test
    fun blockedPermissionDoesNotLatchTicketAndRecoversOnSameStateUpdate() {
        var allowed = false
        var cancels = 0
        val posted = mutableListOf<Pair<GuideNoticeTickets.Ticket, HermesLocale>>()
        val notice =
            GuideNotice(
                context = FakeGuideContext(),
                pause = {},
                resume = {},
                stop = {},
                resolveLocale = { HermesLocale.EN },
                canNotify = { allowed },
                publishNotification = { ticket, locale -> posted.add(ticket to locale) },
                cancelNotification = { cancels++ },
            )
        try {
            notice.update(paused = false, watching = true, active = false)
            assertTrue(posted.isEmpty())
            assertEquals(1, cancels)

            allowed = true
            notice.update(paused = false, watching = true, active = false)
            assertEquals(1, posted.size)
            assertEquals(GuideNoticeStatus.Watching, posted[0].first.status)
            assertEquals(HermesLocale.EN, posted[0].second)

            // Same state while notification remains allowed does not repost.
            notice.update(paused = false, watching = true, active = false)
            assertEquals(1, posted.size)

            // Revoking permission hides the active notice and clears the latched ticket.
            allowed = false
            notice.update(paused = false, watching = true, active = false)
            assertEquals(2, cancels)

            allowed = true
            notice.update(paused = false, watching = true, active = false)
            assertEquals(2, posted.size)
            assertNotEquals(posted[0].first.id, posted[1].first.id)
        } finally {
            notice.close()
        }
    }

    @Test
    fun notifyFailureDoesNotLatchTicketAndRecoversOnSameStateRetry() {
        var shouldThrow = true
        var cancels = 0
        val posted = mutableListOf<Pair<GuideNoticeTickets.Ticket, HermesLocale>>()
        val notice =
            GuideNotice(
                context = FakeGuideContext(),
                pause = {},
                resume = {},
                stop = {},
                resolveLocale = { HermesLocale.ZH_CN },
                canNotify = { true },
                publishNotification = { ticket, locale ->
                    if (shouldThrow) throw SecurityException("permission revoked mid-post")
                    posted.add(ticket to locale)
                },
                cancelNotification = { cancels++ },
            )
        try {
            notice.update(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.UserTouch)
            assertTrue(posted.isEmpty())
            assertEquals(1, cancels)

            shouldThrow = false
            notice.update(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.UserTouch)
            assertEquals(1, posted.size)
            assertEquals(GuideNoticeStatus.Paused, posted[0].first.status)
            assertEquals(GuidePauseReason.UserTouch, posted[0].first.pauseReason)
            assertEquals(HermesLocale.ZH_CN, posted[0].second)

            // Closed notice ignores subsequent updates without reposting.
            notice.close()
            notice.update(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.UserTouch)
            assertEquals(1, posted.size)
        } finally {
            notice.close()
        }
    }

    private class FakeGuideContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this

        override fun getPackageName(): String = "app.hermes.android"

        override fun getSystemServiceName(serviceClass: Class<*>): String? = null

        override fun getSystemService(name: String): Any? = null
    }

    @Test
    fun allGuideNoticeAndPauseReasonKeysExistInXmlAcrossCoreLocales() {
        val resDir = TestXmlResources.resDir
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
                add(R.string.parity_guide_notice_channel_name to "parity_guide_notice_channel_name")
                add(R.string.parity_phone_control_pause to "parity_phone_control_pause")
                add(R.string.parity_phone_control_resume to "parity_phone_control_resume")
                add(R.string.parity_guide_notice_end to "parity_guide_notice_end")
                GuideNoticeStatus.entries.forEach { add(it.titleResId to it.titleResId.resourceKey()) }
                GuidePauseReason.entries.forEach { add(it.labelResId to it.labelResId.resourceKey()) }
            }.distinct()
        for ((folder, locale) in locales) {
            val file = File(resDir, "$folder/strings_parity.xml")
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            val map =
                buildMap {
                    for (i in 0 until nodes.length) {
                        val el = nodes.item(i) as Element
                        put(el.getAttribute("name"), TestXmlResources.unescapeAndroidXml(el.textContent.orEmpty()))
                    }
                }
            for ((resId, name) in keys) {
                val xmlValue = map[name]
                assertTrue("Missing $name in $folder", !xmlValue.isNullOrBlank())
                assertEquals("$folder $name", TestXmlResources.getString(locale, resId), xmlValue)
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse("$folder $name leaked Han", xmlValue!!.any { it in '一'..'龥' })
                }
            }
        }
    }

    private fun Int.resourceKey(): String =
        when (this) {
            R.string.parity_guide_notice_ready -> "parity_guide_notice_ready"
            R.string.parity_guide_notice_watching -> "parity_guide_notice_watching"
            R.string.parity_guide_notice_operating -> "parity_guide_notice_operating"
            R.string.parity_phone_control_paused_title -> "parity_phone_control_paused_title"
            R.string.parity_phone_control_pause_reason_manual -> "parity_phone_control_pause_reason_manual"
            R.string.parity_phone_control_pause_reason_user_touch -> "parity_phone_control_pause_reason_user_touch"
            R.string.parity_phone_control_pause_reason_user_interaction -> "parity_phone_control_pause_reason_user_interaction"
            R.string.parity_phone_control_pause_reason_gesture_cancelled -> "parity_phone_control_pause_reason_gesture_cancelled"
            else -> error("Unexpected resource id: $this")
        }
}
