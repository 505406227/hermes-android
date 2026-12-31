package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import app.hermes.android.designsystem.HermesTheme
import org.junit.Rule
import org.junit.Test

class SessionSidebarLocaleDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun switchingLanguagesUpdatesBothStatusLabelsWithoutChangingTheTitle() {
        val locale = mutableStateOf(HermesLocale.EN)
        val status = mutableStateOf(SessionDisplayStatus.Unconfirmed)
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalHermesLocale provides locale.value,
                    LocalLayoutDirection provides if (locale.value.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    Column {
                        TranscriptDisplayTitle("A", "", null, false, status.value, false)
                        SidebarSessionRow(
                            palette = LocalPalette.current,
                            row = SidebarRow("session", "待确认", status.value.label, displayStatus = status.value),
                            item = null,
                        )
                    }
                }
            }
        }
        ui.onAllNodesWithText("Delivery unknown", useUnmergedTree = true).assertCountEquals(2)
        ui.runOnIdle { locale.value = HermesLocale.AR }
        ui.onAllNodesWithText("التسليم غير مؤكد", useUnmergedTree = true).assertCountEquals(2)
        ui.runOnIdle { status.value = SessionDisplayStatus.NeedsConfirmation }
        ui.onAllNodesWithText("بانتظار التأكيد", useUnmergedTree = true).assertCountEquals(2)
        ui.onNodeWithText("待确认", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun changingLanguageKeepsTheSelectedScopeAndUpdatesTheSearchHint() {
        val state = ChatState()
        val locale = mutableStateOf(HermesLocale.EN)
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalHermesLocale provides locale.value,
                    LocalLayoutDirection provides if (locale.value.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    SessionDrawer(
                        palette = LocalPalette.current,
                        state = state,
                        onLocal = {},
                        onRemote = {},
                        onNewChat = {},
                        onRefresh = {},
                        drawer = rememberDrawerState(DrawerValue.Open),
                        destinations = DrawerDestinations(UnreadSnapshot(), emptyMap(), { null }, {}),
                    ) {}
                }
            }
        }
        ui.onNodeWithText("Private").assertIsSelected()
        ui.onNodeWithContentDescription("Search chats on this device").assertIsDisplayed()
        ui.onNodeWithText("Groups").performClick()
        ui.onNodeWithText("Groups").assertIsSelected()
        ui.runOnIdle { locale.value = HermesLocale.AR }
        ui.onNodeWithText("مجموعات").assertIsSelected()
        ui.onNodeWithContentDescription("البحث في محادثات الهاتف").assertIsDisplayed()
        ui.onNodeWithText("مشاريع").performClick()
        ui.onNodeWithText("مشاريع").assertIsSelected()
        ui.onNodeWithText("لا توجد مشاريع بعد").assertIsDisplayed()
    }
}
