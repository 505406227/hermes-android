package app.hermes.android

import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Uses platform Intent/Uri implementations. No external activity or app function is executed. */
class GuideDirectDeviceTest {
    private fun request(text: String) = GuideRequest(GuideIntent.Do, text)

    private fun page(text: String) = requireNotNull(parseGuideDirect(request(text))).intent()

    @Test
    fun clockEditorsNeverSpecifyCommitArguments() {
        val actions = mapOf(
            "设个07:30的闹钟" to AlarmClock.ACTION_SET_ALARM,
            "设置 5 分钟的计时器" to AlarmClock.ACTION_SET_TIMER,
            "打开闹钟" to AlarmClock.ACTION_SHOW_ALARMS,
            "查看计时器" to AlarmClock.ACTION_SHOW_TIMERS,
        )
        for ((text, expected) in actions) {
            val intent = page(text)
            assertEquals(expected, intent.action)
            assertNull(intent.extras)
            assertNull(intent.data)
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags)
        }
    }

    @Test
    fun mapQueriesStayInOneParameterAndCalendarOnlyOffersADraft() {
        val query = page("地图搜索A&B #1")
        assertEquals(Intent.ACTION_VIEW, query.action)
        assertEquals("geo:0,0?q=A%26B%20%231", query.dataString)
        assertNull(query.extras)
        val draft = page("新建日程：明天 14:00 讨论会")
        assertEquals(Intent.ACTION_INSERT, draft.action)
        assertEquals(CalendarContract.Events.CONTENT_URI, draft.data)
        assertEquals("讨论会", draft.getStringExtra(CalendarContract.Events.TITLE))
        assertTrue(draft.hasExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME))
        assertFalse(draft.hasExtra(Intent.EXTRA_EMAIL))
        assertEquals(2, draft.extras!!.size())
        val web = page("打开网页 https://example.org/news")
        assertEquals(Uri.parse("https://example.org/news"), web.data)
        assertTrue(web.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertNull(web.component)
        assertNull(web.extras)
    }

    @Test
    fun blockedInstructionsStopBeforeTargetLookup() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val grant = GuideGrant(readAll = true, controlAll = true)
        assertNull(guideDirect(context, GuideRequest(GuideIntent.Show, "查看闹钟"), grant) { error("unexpected") })
        assertNotNull(guideDirect(context, request("查看闹钟"), grant) { false })
        val readOnly = GuideGrant(readAll = true)
        assertEquals("请先允许操作时钟", guideDirect(context, request("查看闹钟"), readOnly) { true })
        assertEquals("请先允许填字", guideDirect(context, request("在地图上搜索西湖"), grant) { true })
        assertEquals("请先允许填字", guideDirect(context, request("新建日程：讨论方案"), grant) { true })
    }
}
