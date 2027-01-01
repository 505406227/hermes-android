package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PhoneModelChoiceDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun longModelIdsRemainDistinguishableAndAStaleSelectionCannotReplaceTheFilteredChoice() {
        val prefix = "provider/" + "x".repeat(178)
        val first = "$prefix-aaaa"
        val second = "$prefix-bbbb"
        assertTrue(PhoneProtocol.modelId.matches(first) && PhoneProtocol.modelId.matches(second))
        val models = listOf(first, second) + List(20) { "other-$it" }
        val selected = mutableListOf<String>()
        val size = mutableStateOf(DpSize(300.dp, 140.dp))
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size.value)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    ProvideHermesLocaleLayoutDirection(HermesLocale.AR) {
                        HermesTheme {
                            LocalModelOptions(first, models) { selected += it }
                        }
                    }
                }
            }
        }
        val list = ui.onNodeWithTag("local-model-list")
        val query = ui.onNodeWithTag("local-model-query")
        list.performScrollToNode(hasText(first))
        val row = ui.onNodeWithText(first).assertIsDisplayed().assertIsSelected()
        val layouts = mutableListOf<TextLayoutResult>()
        ui
            .onNodeWithText(first, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        assertFalse(layouts.single().hasVisualOverflow)
        val stale = requireNotNull(row.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        list.performScrollToNode(hasTestTag("local-model-query"))
        query.performTextReplacement(" BBBB ")
        ui.runOnIdle {
            invokeDetached(stale)
            assertTrue(selected.isEmpty())
            size.value = DpSize(300.dp, 520.dp)
        }
        query.assertTextContains(" BBBB ")
        list.performScrollToNode(hasText(second))
        ui.onNodeWithText(second).assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(listOf(second), selected) }
    }

    @Test
    fun theLivePickerReturnsOnlyTheTappedModelAndReopensWithAnEmptyFilter() {
        val current = mutableStateOf("manual")
        val picks = mutableListOf<String>()
        val models = List(12) { "example-$it" }
        ui.setContent {
            ProvideHermesLocaleLayoutDirection(HermesLocale.EN) {
                HermesTheme {
                    LocalModelChoice(current.value, models, false) {
                        current.value = it
                        picks += it
                    }
                }
            }
        }
        val open = ui.onNodeWithTag("local-choices")
        open.performClick()
        val query = ui.onNodeWithTag("local-model-query")
        query.performTextReplacement("does-not-match")
        val list = ui.onNodeWithTag("local-model-list")
        list.performScrollToNode(hasText("No matching models"))
        ui.onNodeWithText("No matching models").assertIsDisplayed()
        ui.runOnIdle { assertTrue(picks.isEmpty()) }
        list.performScrollToNode(hasTestTag("local-model-query"))
        query.performTextReplacement("example-11")
        val option = hasTestTag("local-model-option") and hasText("example-11")
        list.performScrollToNode(option)
        ui.onNode(option).assertIsDisplayed().performClick()
        ui.onNodeWithTag("local-model").assertTextContains("example-11")
        open.performClick()
        list.performScrollToNode(hasText("example-0"))
        ui.onNodeWithText("example-0").assertIsDisplayed()
        list.performScrollToNode(option)
        ui.onNode(option).assertIsSelected()
        ui.runOnIdle { assertEquals(listOf("example-11"), picks) }
    }

    @Test
    fun aQueuedCatalogClickRechecksTheDestinationBeforeReading() {
        var stillDisplayed = true
        var reads = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
        val services = ServiceAvailability(routes = MutableStateFlow(network))
        val target = catalogTarget("test", PhoneProtocol.endpoint(PhoneProtocol.OLLAMA), Provider.API_MODE_CHAT_COMPLETIONS)
        ui.setContent {
            HermesTheme {
                PhoneModelPicker(
                    services = services,
                    target = target,
                    model = "manual",
                    usable = true,
                    onChange = { error("Do not replace the entered model") },
                    isCurrent = { stillDisplayed },
                ) {
                    reads++
                    listOf("first")
                }
            }
        }
        val read = ui.onNodeWithTag("local-discover")
        val old = requireNotNull(read.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        ui.runOnIdle {
            stillDisplayed = false
            assertTrue(old())
        }
        ui.runOnIdle {
            assertEquals(0, reads)
            stillDisplayed = true
        }
        read.performClick()
        ui.onNodeWithTag("local-choices").assertIsDisplayed()
        ui.runOnIdle { assertEquals(1, reads) }
    }

    @Test
    fun changingLanguageKeepsTheLoadedChoicesAndARevokedGrantClearsThemWithoutAnotherRequest() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
        val services = ServiceAvailability(routes = MutableStateFlow(network))
        val target = catalogTarget("sample", PhoneProtocol.endpoint(PhoneProtocol.OLLAMA), Provider.API_MODE_CHAT_COMPLETIONS)
        val locale = mutableStateOf(HermesLocale.ZH_CN)
        var reads = 0
        ui.setContent {
            ProvideHermesLocaleLayoutDirection(locale.value) {
                HermesTheme {
                    PhoneModelPicker(services, target, "manual", true, onChange = { error("No implicit edits") }) {
                        reads++
                        listOf("first", "second", "first")
                    }
                }
            }
        }
        ui.onNodeWithTag("local-discover").performClick()
        ui.onNodeWithText("已读取 2 个可选模型").assertIsDisplayed()
        ui.runOnIdle { locale.value = HermesLocale.JA }
        val loadedText = context.forHermesLocale(locale.value).getString(R.string.parity_phone_loaded, 2)
        ui.onNodeWithText(loadedText).assertIsDisplayed()
        ui.onNodeWithTag("local-choices").assertIsDisplayed()
        ui.runOnIdle { services.begin(target).failure(ServiceIssue.PERMISSION) }
        ui.onNodeWithTag("local-choices").assertDoesNotExist()
        ui.onNodeWithText(catalogProblem(context, ServiceIssue.PERMISSION, locale.value)).assertIsDisplayed()
        ui.runOnIdle { services.forget(target) }
        ui.onNodeWithTag("local-choices").assertDoesNotExist()
        ui.onNodeWithTag("local-model").assertTextContains("manual")
        ui.runOnIdle { assertEquals(1, reads) }
    }

    @Test
    fun changingTheCatalogWhileTheSheetIsOpenRetiresTheFilterAndOldSelection() {
        val choices = mutableStateOf(List(10) { "item-$it" })
        val selected = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                LocalModelOptions("item-0", choices.value) { selected += it }
            }
        }
        ui.onNodeWithTag("local-model-query").performTextReplacement("item-8")
        val previous = ui.onNode(hasTestTag("local-model-option") and hasText("item-8")).fetchSemanticsNode()
        val click = requireNotNull(previous.config[SemanticsActions.OnClick].action)
        ui.runOnIdle { choices.value = listOf("next") }
        ui.onNodeWithTag("local-model-query").assertDoesNotExist()
        ui.onNodeWithText("next").assertIsDisplayed()
        ui.runOnIdle {
            invokeDetached(click)
            assertTrue(selected.isEmpty())
        }
        ui.onNodeWithText("next").performClick()
        ui.runOnIdle { assertEquals(listOf("next"), selected) }
    }

    private fun invokeDetached(action: () -> Boolean) {
        val result = runCatching(action)
        val error = result.exceptionOrNull()
        if (error != null) {
            assertTrue(
                "Unexpected error: $error",
                error is IllegalStateException && error.message?.contains("not currently attached") == true,
            )
        } else {
            assertTrue(result.getOrThrow())
        }
    }
}
