package app.hermes.android

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class SettingsRecoveryDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun wallpaperPreviewOnlyReceivesChangesAtWholeSteps() {
        val opacity = mutableStateOf(5)
        val changes = mutableListOf<Int>()
        ui.setContent {
            HermesTheme {
                AppearanceSlider(opacity.value, 3..20, 0, "不透明度") { next ->
                    changes.add(next)
                    opacity.value = next
                }
            }
        }
        for (target in listOf(5.1f, 7f, 7.1f, 6f)) {
            ui.onNodeWithContentDescription("不透明度").performSemanticsAction(SemanticsActions.SetProgress) { it(target) }
        }
        ui.runOnIdle { assertEquals(listOf(7, 6), changes) }
    }

    @Test fun backClosesThePickerBeforeLeavingAndKeepsTheDraftWithoutSavingIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "prompt-recovery-" + UUID.randomUUID()
        val preferences = BotProfilePreferences(context.getSharedPreferences(name, Context.MODE_PRIVATE), "https://example.invalid")
        val initial = PhonePrompts(everyEnabled = true, blocks = listOf(PromptBlock("样本", "原文")))
        val model = mutableStateOf(initial)
        var exits = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        try {
            ui.setContent {
                dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                HermesTheme {
                    PromptBlocksScreen(
                        owner = "review",
                        profile = "review",
                        preferences = preferences,
                        chatContract = null,
                        model = model.value,
                        onSave = { model.value = it },
                        onBack = { exits++ },
                    )
                }
            }
            ui.onNodeWithText("样本").performScrollTo().performClick()
            ui.onNodeWithTag("block-body").performTextReplacement("未保存的草稿")
            ui.onNodeWithText(PromptPhase.Every.label).performScrollTo().performClick()
            ui.onNodeWithText(PromptPhase.First.label).assertExists()
            ui.runOnIdle { dispatcher.onBackPressed() }
            ui.onNodeWithText(PromptPhase.First.label).assertDoesNotExist()
            ui.onNodeWithText("未保存的草稿").assertExists()
            ui.runOnIdle { dispatcher.onBackPressed() }
            ui.onNodeWithText("提示词区块").assertExists()
            ui.runOnIdle {
                assertEquals(0, exits)
                assertEquals(initial, model.value)
            }
            ui.onNodeWithText("样本").performScrollTo().performClick()
            ui.onNodeWithText("未保存的草稿").assertExists()
            ui.runOnIdle { model.value = initial.copy(blocks = listOf(PromptBlock("样本", "外部变化"))) }
            ui.onNodeWithText("另存为新区块").performClick()
            ui.runOnIdle {
                assertEquals(listOf("外部变化", "未保存的草稿"), model.value.blocks.map { it.body })
                assertEquals(0, exits)
            }
        } finally {
            context.deleteSharedPreferences(name)
        }
    }
}
