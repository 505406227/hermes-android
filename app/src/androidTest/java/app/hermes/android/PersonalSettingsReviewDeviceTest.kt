package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePackSpec
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class PersonalSettingsReviewDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = "review-${UUID.randomUUID()}"
    private val prefs = target.getSharedPreferences(file, Context.MODE_PRIVATE)
    private val store =
        PersonalSettingsStore(
            BotProfilePreferences(prefs, "fixture"),
            TranscriptDisplaySettings(prefs),
            HermesThemePreferences(prefs),
        )
    private var busy by mutableStateOf(false)
    private var visible by mutableStateOf(true)
    private var confirmations = 0
    private val unsupported =
        JSONObject()
            .put("format", "hermes-mobile-preferences")
            .put("version", 1)
            .put("appearance", JSONObject().put("format", "old").put("version", 1))

    @After
    fun clean() {
        target.deleteSharedPreferences(file)
    }

    private fun show(review: ImportReview?) {
        val contents = review?.after ?: store.snapshot()
        ui.setContent {
            val density = if (review == null) 1f else LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, 1.8f)) {
                HermesTheme(HermesThemePackSpec()) {
                    if (visible) {
                        Box(Modifier.requiredWidth(if (review == null) 680.dp else 320.dp)) {
                            PersonalSettingsReview(
                                contents,
                                review,
                                busy,
                                report = null,
                                onBack = { visible = false },
                                onConfirm = { confirmations++ },
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun partialImportShowsRejectedThemeAndConditionsWithoutApplyingOnCancel() {
        val depth = SelfAppControlGuard.protectedScreenDepth
        val block =
            PromptBlock(
                body = "示例正文",
                phase = PromptPhase.First,
                enabled = false,
                conditions = listOf(PromptCondition(ConditionField.Charging, ConditionOp.Equals, "true")),
            )
        val template = SavedPrompt("示例", listOf(block))
        val review = store.preview(unsupported.put("templates", encodePromptItems(listOf(template))).toString())
        show(review)
        ui.onNodeWithText(HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE, substring = true).performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertEquals(depth + 1, SelfAppControlGuard.protectedScreenDepth) }
        ui.onNodeWithText("示例正文").assertDoesNotExist()
        ui.onNodeWithTag("settings-template-0").performScrollTo().performClick()
        ui.onNodeWithText("已停用 · 首次对话").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("充电中 · 是").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("示例正文").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("settings-transfer-confirm").performScrollTo().assertIsEnabled()
        val backLabel = target.forHermesLocale(HermesLocale.ZH_CN).getString(R.string.parity_top_back)
        ui.onNodeWithContentDescription(backLabel).performClick()
        ui.onNodeWithTag("settings-transfer-confirm").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(depth, SelfAppControlGuard.protectedScreenDepth)
            assertEquals(0, confirmations)
            assertEquals(review.before, store.snapshot())
        }
    }

    @Test
    fun skippedOnlyIsNotDescribedAsIdenticalOrActionable() {
        show(store.preview(unsupported.toString()))
        ui.onNodeWithText("与当前配置相同").assertDoesNotExist()
        ui.onNodeWithText("没有可应用的更改").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("settings-transfer-confirm").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun exportWaitsForExplicitActionAndBlocksReentryWhileBusy() {
        show(null)
        ui.onNodeWithText("选择保存位置").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(0, confirmations)
            busy = true
        }
        val backLabel = target.forHermesLocale(HermesLocale.ZH_CN).getString(R.string.parity_top_back)
        ui.onNodeWithContentDescription(backLabel).assertIsNotEnabled()
        ui.onNodeWithTag("settings-transfer-confirm").assertIsNotEnabled()
        ui.runOnIdle { busy = false }
        ui.onNodeWithTag("settings-transfer-confirm").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(1, confirmations) }
    }
}
