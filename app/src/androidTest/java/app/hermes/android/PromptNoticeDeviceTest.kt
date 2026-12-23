package app.hermes.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PromptNoticeDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun insertVariableIntoFocusedPromptWithoutTutorialCards() {
        val value = PhonePrompts(firstEnabled = true, everyTurn = "原文")
        var saved: PhonePrompts? = null
        ui.setContent {
            HermesTheme { ProfileSettingsCustomPrompts(value, {}, onSave = { saved = it }) }
        }
        ui.onNodeWithText("可用 {{时间}}", substring = true).assertDoesNotExist()
        ui.onAllNodes(hasSetTextAction())[0].performClick()
        ui.onNodeWithText("插入变量").performClick()
        ui.onNodeWithText("时区").performClick()
        ui.onNodeWithText("保存").performClick()
        ui.runOnIdle { assertEquals(value.copy(firstTurn = "{{时区}}"), saved) }
    }

    @Test fun plainTextPreviewDoesNotOfferRefreshOrShowLoadingCopy() {
        ui.setContent {
            HermesTheme {
                ProfileSettingsPromptPreview(PhonePreview.FULL_FIRST, PhonePrompts(firstTurn = "只发这行")) {}
            }
        }
        ui.onNodeWithText("只发这行").assertIsDisplayed()
        ui.onNodeWithText("正在读取…").assertDoesNotExist()
        ui.onNodeWithText("刷新").assertDoesNotExist()
    }
}
