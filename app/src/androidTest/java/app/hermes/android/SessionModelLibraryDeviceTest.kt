package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class SessionModelLibraryDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val key = "test-picker-${UUID.randomUUID()}"
    private val storage = context.getSharedPreferences(key, Context.MODE_PRIVATE)
    private val prefs = BotProfilePreferences(storage, "account-a")
    private val calls = mutableListOf<String>()
    private val catalog =
        ModelCatalogSnapshot(
            listOf(
                DesensitizedModelProvider("a", "同名", listOf("shared")),
                DesensitizedModelProvider("b", "同名", listOf("shared")),
            ),
        )

    @After
    fun tearDown() {
        context.deleteSharedPreferences(key)
    }

    @Test
    fun favoriteDoesNotSwitchAndCannotCrossAccountBotOrRevocation() {
        var granted = true
        val library = ModelLibrary(prefs, "default") { granted }
        val watch = ModelCatalogWatch(emptyFlow(), 1, { false }, library = library) { granted }
        ui.setContent {
            HermesTheme {
                var menu by remember { mutableStateOf<SessionMenu?>(null) }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    SessionChoiceBar(
                        SessionChoiceControls(
                            state = SessionParameterState(visible = true, provider = "a", model = "shared", canSwitchModel = true),
                            menu = menu,
                            catalog = catalog,
                            catalogWatch = watch,
                            summary = null,
                            busy = false,
                            open = { menu = it },
                            dismiss = { menu = null },
                            selectModel = { provider, model -> calls += "$provider/$model" },
                            selectEffort = {},
                        ),
                    )
                }
            }
        }
        ui.onNodeWithTag("session-model").performClick()
        ui.onNodeWithText("同名 · b").assertIsDisplayed()
        ui
            .onNodeWithTag("favorite-b/shared")
            .assertIsDisplayed()
            .performClick()
            .assertIsSelected()
        ui.runOnIdle {
            assertTrue(calls.isEmpty())
            assertEquals(setOf("b/shared"), prefs.favoriteModels("default"))
            assertTrue(prefs.favoriteModels("other").isEmpty())
            assertTrue(BotProfilePreferences(storage, "account-b").favoriteModels("default").isEmpty())
            granted = false
            library.toggle("b/shared")
            assertEquals(setOf("b/shared"), prefs.favoriteModels("default"))
        }
    }

    @Test
    fun unavailableSpeedIsReadableWithoutScrollingTheChipsAtDoubleFontSize() {
        val library = ModelLibrary(prefs, "default") { true }
        val watch = ModelCatalogWatch(emptyFlow(), 1, { false }, library = library) { true }
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                HermesTheme(darkTheme = true) {
                    var menu by remember { mutableStateOf<SessionMenu?>(null) }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        SessionChoiceBar(
                            SessionChoiceControls(
                                state =
                                    SessionParameterState(
                                        visible = true,
                                        provider = "a",
                                        model = "shared",
                                        canSwitchModel = true,
                                        fastIssue = ControlIssue.Model,
                                    ),
                                menu = menu,
                                catalog = catalog,
                                catalogWatch = watch,
                                summary = null,
                                busy = false,
                                open = { menu = it },
                                dismiss = { menu = null },
                                selectModel = { _, _ -> error("The status must not change the model") },
                                selectEffort = {},
                            ),
                        )
                    }
                }
            }
        }
        ui.onNodeWithTag("session-model").performClick()
        val frame =
            ui
                .onNodeWithTag("choice-popup")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow
        val status =
            ui
                .onNodeWithTag("model-speed-status")
                .assertIsDisplayed()
                .assertTextEquals("极速 · 当前模型未提供此功能")
        val bounds = status.fetchSemanticsNode().boundsInWindow
        val layouts = mutableListOf<TextLayoutResult>()
        status.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val result = layouts.single()
        assertTrue(!result.hasVisualOverflow)
        assertTrue(bounds.left >= frame.left - 1 && bounds.right <= frame.right + 1)
        assertTrue(bounds.width + 1 >= result.size.width && bounds.height + 1 >= result.size.height)
        ui.onNodeWithTag("model-list").assertIsDisplayed()
    }

    @Test
    fun cachedModelsCanBeInspectedButCannotBeAppliedOffline() {
        ui.setContent {
            HermesTheme {
                var menu by remember { mutableStateOf<SessionMenu?>(null) }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    SessionChoiceBar(
                        SessionChoiceControls(
                            state =
                                SessionParameterState(visible = true, provider = "a", model = "shared", canSwitchModel = true)
                                    .withRestrictions(ControlIssue.Offline, null),
                            menu = menu,
                            catalog = catalog,
                            summary = null,
                            busy = false,
                            open = { menu = it },
                            dismiss = { menu = null },
                            selectModel = { provider, model -> calls += "$provider/$model" },
                            selectEffort = {},
                        ),
                    )
                }
            }
        }
        ui.onNodeWithTag("session-model").performClick()
        ui.onNodeWithTag("model-b/shared").assertIsDisplayed().assertIsNotEnabled()
        ui.runOnIdle { assertTrue(calls.isEmpty()) }
    }
}
