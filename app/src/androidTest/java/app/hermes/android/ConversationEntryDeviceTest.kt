package app.hermes.android

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ConversationEntryDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val visible = mutableStateOf(true)
    private val busy = mutableStateOf(false)
    private val head = mutableStateOf(0)
    private lateinit var list: LazyListState

    private fun open() {
        ui.setContent {
            list = rememberLazyListState(12, 37)
            val first = head.value
            ConversationListEntry(list, visible.value, busy.value, first)
            LazyColumn(Modifier.testTag("list").height(320.dp), state = list) {
                items(60, key = { first + it }) { Text("会话 ${it + first}", Modifier.height(64.dp)) }
            }
        }
        ui.waitForIdle()
    }

    @Test fun activeReturnResetsIndexAndOffsetAndStaysAtTheHeadDuringRefresh() {
        open()
        ui.runOnIdle {
            assertEquals(12, list.firstVisibleItemIndex)
            assertEquals(37, list.firstVisibleItemScrollOffset)
            visible.value = false
            busy.value = true
        }
        ui.runOnIdle {
            assertEquals(12, list.firstVisibleItemIndex)
            visible.value = true
        }
        ui.runOnIdle {
            assertEquals(0, list.firstVisibleItemIndex)
            assertEquals(0, list.firstVisibleItemScrollOffset)
            head.value = -1
        }
        ui.runOnIdle { assertEquals(-1, list.layoutInfo.visibleItemsInfo.first().key) }
    }

    @Test fun anActiveRowCanArriveLateButCannotOverruleADrag() {
        open()
        ui.runOnIdle { busy.value = true }
        ui.runOnIdle { assertEquals(0, list.firstVisibleItemIndex) }
        ui.onNodeWithTag("list").performTouchInput { swipeUp() }
        ui.runOnIdle {
            assertTrue(list.firstVisibleItemIndex > 0)
            busy.value = false
        }
        ui.runOnIdle { head.value = -1; busy.value = true }
        ui.runOnIdle {
            assertTrue(list.firstVisibleItemIndex > 0)
            visible.value = false
        }
        ui.runOnIdle { visible.value = true }
        ui.runOnIdle { assertEquals(0, list.firstVisibleItemIndex) }
    }

    @Test fun enteringWithActiveDataSkipsRestorationAndAnIdleReturnKeepsThePosition() {
        busy.value = true
        open()
        ui.runOnIdle { assertEquals(0, list.firstVisibleItemIndex) }
        ui.onNodeWithTag("list").performTouchInput { swipeUp() }
        val index = ui.runOnIdle { list.firstVisibleItemIndex }
        ui.runOnIdle { visible.value = false; busy.value = false }
        ui.runOnIdle { visible.value = true }
        ui.runOnIdle {
            assertTrue(index > 0)
            assertEquals(index, list.firstVisibleItemIndex)
        }
    }
}
