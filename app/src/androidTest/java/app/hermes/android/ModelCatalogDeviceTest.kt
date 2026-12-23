package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ModelCatalogDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun catalog(vararg ids: String) = ModelCatalogSnapshot(listOf(DesensitizedModelProvider("one", "One", ids.toList())))

    @Test
    fun visiblePickerKeepsCachedRowsRereadsAndReleasesOnDismiss() {
        val changes = MutableSharedFlow<Long?>(extraBufferCapacity = 1)
        val watch = ModelCatalogWatch(changes.onSubscription { emit(null) }, 1, { false }) { it == 5L }
        val choices = mutableStateOf(catalog("first"))
        val menu = mutableStateOf<SessionMenu?>(null)
        val reads = mutableStateOf(0)
        val selections = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                val state = SessionParameterState(visible = true, provider = "one", model = "first", canSwitchModel = true)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    SessionChoiceBar(
                        SessionChoiceControls(
                            state = state,
                            menu = menu.value,
                            catalog = choices.value,
                            catalogWatch = watch,
                            summary = null,
                            busy = false,
                            loading = reads.value == 1,
                            open = { menu.value = it },
                            dismiss = { menu.value = null },
                            selectModel = { _, model -> selections += model },
                            selectEffort = {},
                            retry = { reads.value++ },
                        ),
                    )
                }
            }
        }
        ui.runOnIdle { assertEquals(0, changes.subscriptionCount.value) }
        ui.onNodeWithTag("session-model").performClick()
        ui.waitUntil(5000) { reads.value == 1 }
        ui.onNodeWithTag("model-one/first").assertIsDisplayed()
        ui.runOnIdle {
            choices.value = catalog("first", "second")
            assertTrue(changes.tryEmit(5))
        }
        ui.waitUntil(5000) { reads.value == 2 }
        ui.onNodeWithTag("model-one/second").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf("second"), selections)
            menu.value = null
        }
        ui.waitUntil(5000) { changes.subscriptionCount.value == 0 }
        assertTrue(changes.tryEmit(5))
        ui.runOnIdle { assertEquals(2, reads.value) }
        ui.onNodeWithTag("session-model").performClick()
        ui.waitUntil(5000) { reads.value == 3 }
    }

    @Test
    fun catalogReplacementsDoNotClearSearchOrChangeTheDraft() {
        val options = mutableStateOf(catalog("match-a", "other"))
        val chosen = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                ModelCatalogSearchContent(
                    catalog = options.value,
                    selectedProvider = "",
                    selectedModel = "",
                    onSelect = { _, model -> chosen += model },
                    showFilterAndSortControls = false,
                )
            }
        }
        ui.onNodeWithContentDescription("搜索模型或服务商").performTextInput("match")
        ui.onNodeWithText("other").assertDoesNotExist()
        ui.runOnIdle { options.value = catalog("match-b", "other") }
        ui.onNodeWithText("other").assertDoesNotExist()
        ui.onNodeWithText("match-b").assertIsDisplayed()
        ui.runOnIdle { assertTrue(chosen.isEmpty()) }
    }
}
