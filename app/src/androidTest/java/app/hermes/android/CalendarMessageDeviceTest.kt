package app.hermes.android

import android.content.ContextWrapper
import android.content.Intent
import android.provider.CalendarContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CalendarMessageDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val day = """BEGIN:VEVENT
SUMMARY:周末去看展
DTSTART;VALUE=DATE:20270501
DTEND;VALUE=DATE:20270502
LOCATION:东馆
END:VEVENT"""

    @Test fun aVisibleCompleteEventHandsOffOneDraftAndReadOnlyNeverWrites() {
        val body = "选好了。\n\n~~~ics\n$day\n~~~"
        val visible = mutableStateOf(body.length - 4)
        val enabled = mutableStateOf(true)
        val intents = mutableListOf<Intent>()
        ui.setContent {
            val context = LocalContext.current
            val target =
                object : ContextWrapper(context) {
                    override fun startActivity(intent: Intent) {
                        intents += intent
                    }
                }
            CompositionLocalProvider(LocalContext provides target) {
                HermesTheme {
                    AssistantMessageBody(
                        LocalPalette.current,
                        body,
                        visibleCharacters = visible.value,
                        calendarActions = enabled.value,
                    )
                }
            }
        }
        ui.onNodeWithContentDescription("加入系统日历").assertDoesNotExist()
        ui.runOnIdle { visible.value = body.length }
        ui.onNodeWithText("周末去看展").assertExists()
        ui.onNodeWithText("东馆").assertExists()
        ui.onNodeWithText("ics").assertDoesNotExist()
        ui.onNodeWithContentDescription("复制日历原文").assertExists()
        ui.onAllNodesWithContentDescription("加入系统日历").assertCountEquals(1)
        ui.runOnIdle { assertTrue(intents.isEmpty()) }
        ui.onNodeWithContentDescription("加入系统日历").performClick()
        ui.runOnIdle {
            val intent = intents.single()
            assertEquals(Intent.ACTION_INSERT, intent.action)
            assertEquals(CalendarContract.Events.CONTENT_URI, intent.data)
            assertTrue(intent.getBooleanExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false))
            assertEquals("东馆", intent.getStringExtra(CalendarContract.Events.EVENT_LOCATION))
            assertEquals("周末去看展", intent.getStringExtra(CalendarContract.Events.TITLE))
            enabled.value = false
        }
        ui.onNodeWithText("周末去看展").assertExists()
        ui.onNodeWithContentDescription("加入系统日历").assertDoesNotExist()
        ui.onNodeWithContentDescription("复制日历原文").assertDoesNotExist()
    }

    @Test fun preserveComplexCalendarInsteadOfLosingTheAlarm() {
        val alarm = day.replace("END:VEVENT", "BEGIN:VALARM\nACTION:DISPLAY\nTRIGGER:-PT20M\nEND:VALARM\nEND:VEVENT")
        val body = mutableStateOf("BEGIN:VCALENDAR\nVERSION:2.0\n$alarm\nEND:VCALENDAR")
        ui.setContent { HermesTheme { AssistantMessageBody(LocalPalette.current, body.value, calendarActions = true) } }
        ui.onNodeWithText("周末去看展").assertExists()
        ui.onNodeWithText("查看日历原文").performClick()
        ui.onNodeWithText("收起原文").assertExists()
        ui.onNodeWithContentDescription("加入系统日历").assertDoesNotExist()
        ui.runOnIdle { body.value = "~~~ics\nNOT AN EVENT\n~~~" }
        ui.onNodeWithText("ics").assertExists()
        ui.onNodeWithText("日程").assertDoesNotExist()
    }
}
