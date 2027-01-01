package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Regression test for #1060: bot IDs named "external" or "all" must not collide with static LazyRow keys. */
class SessionSidebarFilterKeyDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun activityCountFollowsLocaleAndClearsWithoutChangingTheDestination() {
        val locale = mutableStateOf(HermesLocale.EN)
        val count = mutableStateOf(2)
        val selected = mutableListOf<HomeTab>()
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = locale.value) {
                    SidebarWorkbenchStrip(
                        destinations =
                            DrawerDestinations(
                                total = UnreadSnapshot(),
                                rows = emptyMap(),
                                prepareMark = { null },
                                select = { selected.add(it) },
                                pendingActivityCount = count.value,
                            ),
                        onClose = {},
                    )
                }
            }
        }
        val activity = ui.onNodeWithTag("drawer-Activity")
        activity.assert(hasStateDescription("To review (2)"))
        ui.runOnIdle { locale.value = HermesLocale.AR }
        ui.onNodeWithText("النشاط").performClick()
        val arContext = InstrumentationRegistry.getInstrumentation().targetContext.forHermesLocale(HermesLocale.AR)
        activity.assert(hasStateDescription(arContext.getString(R.string.parity_sidebar_review_count, 2)))
        ui.runOnIdle {
            assertEquals(listOf(HomeTab.Activity), selected)
            count.value = 0
        }
        assertTrue(SemanticsProperties.StateDescription !in activity.fetchSemanticsNode().config)
    }

    @Test
    fun botIdsNamedExternalAndAllRenderScrollAndSwitchWithoutDuplicateKeyCrash() {
        val state = ChatState()
        val botsState = mutableStateOf<List<SidebarBotFilterOption>>(emptyList())
        val selectedBot = mutableStateOf<String?>(null)
        val includeExternal = mutableStateOf(false)
        val drawerOpen = mutableStateOf(false)
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                val drawer = rememberDrawerState(DrawerValue.Closed)
                val open = drawerOpen.value
                androidx.compose.runtime.LaunchedEffect(open) {
                    if (open) drawer.open() else drawer.close()
                }
                Box(Modifier.fillMaxSize()) {
                    SessionDrawer(
                        palette = LocalPalette.current,
                        state = state,
                        onLocal = {},
                        onRemote = {},
                        onNewChat = {},
                        onRefresh = {},
                        drawer = drawer,
                        botFilterOptions = botsState.value,
                        selectedBotFilter = selectedBot.value,
                        onSelectBotFilter = { selectedBot.value = it },
                        supportsExternalChannelsToggle = true,
                        includeExternalChannels = includeExternal.value,
                        onToggleExternalChannels = { includeExternal.value = it },
                    ) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
                    }
                }
            }
        }

        // Late-arriving directory containing upstream-legal bot ID "external" while drawer is closed.
        ui.runOnIdle {
            botsState.value =
                listOf(
                    SidebarBotFilterOption("default", "默认"),
                    SidebarBotFilterOption("external", "外联"),
                )
        }
        ui.waitForIdle()
        ui.runOnIdle { drawerOpen.value = true }
        ui.waitForIdle()
        ui.onNodeWithText("外联").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("external", selectedBot.value) }
        ui.onNodeWithText("其他渠道").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(includeExternal.value) }

        // Close, swap directory to "default" + "all", reopen, and click chip.
        ui.runOnIdle {
            drawerOpen.value = false
            selectedBot.value = null
            botsState.value =
                listOf(
                    SidebarBotFilterOption("default", "默认"),
                    SidebarBotFilterOption("all", "总控"),
                )
        }
        ui.waitForIdle()
        ui.runOnIdle { drawerOpen.value = true }
        ui.waitForIdle()
        ui.onNodeWithText("总控").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("all", selectedBot.value) }
    }
}
