package app.hermes.android

import android.content.ComponentName
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class GuideSetupDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val notes = PhoneAssistTarget(ComponentName("test.notes", "Notes"), "笔记")
    private val reader = PhoneAssistTarget(ComponentName("test.reader", "Reader"), "阅读器")
    private val browser = PhoneAssistTarget(ComponentName("test.browser", "Browser"), "浏览器")
    private val revision = mutableIntStateOf(0)
    private val enabled = mutableStateOf(true)
    private val route = mutableStateOf(GuideRouteStatus.Ready)
    private var catalog = listOf(notes, reader, browser)
    private var loads = 0
    private var target: PhoneAssistTarget? = null
    private var goal: GuideGrant? = null

    private fun open() {
        ui.setContent {
            HermesTheme {
                GuideSetup(
                    bot = "助手",
                    location = "example.org",
                    serviceEnabled = enabled.value,
                    resumeVersion = revision.intValue,
                    route = route.value,
                    retryRoute = { route.value = GuideRouteStatus.Ready },
                    back = {},
                    openSettings = {},
                    loadTargets = {
                        loads++
                        catalog
                    },
                ) { app, request ->
                    target = app
                    goal = request
                }
            }
        }
    }

    private fun toggle(label: String) = ui.onNode(isToggleable() and hasText(label))

    private fun start() = ui.onNodeWithText("允许操作手机").performScrollTo()

    private fun choose(
        index: Int,
        vararg labels: String,
    ) {
        ui.onAllNodesWithText("指定应用")[index].performScrollTo().performClick()
        labels.forEach { toggle(it).performClick() }
        ui.onNodeWithText("完成").performClick()
    }

    @Test fun followingIsExplicitAndNeedsNeitherATaskNorTheInstalledAppList() {
        open()
        start().assertIsNotEnabled()
        ui.onAllNodesWithText("想做什么").assertCountEquals(0)
        ui.onAllNodesWithText("主动说话").assertCountEquals(0)
        ui.onAllNodesWithText("实况").assertCountEquals(0)
        toggle("允许填字").assertIsOff().assertIsNotEnabled()
        ui.onNodeWithText("跟随我").performScrollTo().performClick()
        ui.onNodeWithText("只看").assertIsSelected()
        start().assertIsEnabled().performClick()
        ui.runOnIdle {
            assertEquals(0, loads)
            assertNull(target)
            assertEquals(GuideGrant(readAll = true), goal)
        }
    }

    @Test fun separateScopesShareOneListAndRemovingAnAppRevokesItsActions() {
        open()
        choose(0, notes.label, reader.label)
        ui.onAllNodesWithText("指定应用")[1].performScrollTo().performClick()
        ui.onAllNodesWithText(browser.label).assertCountEquals(0)
        toggle(reader.label).performClick()
        ui.onNodeWithText("完成").performClick()
        toggle("允许填字").performScrollTo().performClick()
        start().performClick()
        ui.runOnIdle {
            assertEquals(1, loads)
            assertNull(target)
            assertEquals(
                GuideGrant(apps = setOf(notes.pkg, reader.pkg), controls = setOf(reader.pkg), fill = true),
                goal,
            )
            catalog = listOf(notes, browser)
            revision.intValue++
        }
        toggle("允许填字").assertIsOff().assertIsNotEnabled()
        start().performClick()
        ui.runOnIdle {
            assertEquals(2, loads)
            assertEquals(GuideGrant(apps = setOf(notes.pkg)), goal)
        }
    }

    @Test fun returningFromSystemSettingsDoesNotStartOrExpandControl() {
        enabled.value = false
        open()
        ui.onNodeWithText("跟随我").performClick()
        ui.onAllNodesWithText("跟随我")[1].performScrollTo().performClick()
        toggle("允许填字").performScrollTo().performClick()
        start().assertIsNotEnabled()
        ui.onNodeWithText("开启无障碍服务").performScrollTo().performClick()
        ui.runOnIdle {
            enabled.value = true
            revision.intValue++
        }
        toggle("允许填字").assertIsOn()
        choose(0, notes.label)
        toggle("允许填字").assertIsOff().assertIsNotEnabled()
        ui.runOnIdle { assertNull(goal) }
        start().performClick()
        ui.runOnIdle { assertEquals(GuideGrant(apps = setOf(notes.pkg)), goal) }
    }

    @Test fun startDoesNotEnableReadOrBypassAnUnavailableBot() {
        open()
        ui.onNodeWithText("跟随我").performScrollTo().performClick()
        ui.onAllNodesWithText("读取页面").assertCountEquals(0)
        start().assertIsEnabled()
        for (status in listOf(
            GuideRouteStatus.Checking,
            GuideRouteStatus.Unsupported,
            GuideRouteStatus.Reselect,
            GuideRouteStatus.Denied,
            GuideRouteStatus.Ambiguous,
            GuideRouteStatus.Offline,
        )) {
            ui.runOnIdle { route.value = status }
            start().assertIsNotEnabled()
        }
        ui.runOnIdle { assertNull(goal) }
        ui.onNodeWithText("重试").performScrollTo().performClick()
        start().assertIsEnabled()
        ui.runOnIdle { assertNull(goal) }
    }

    @Test fun openingAnAppRequiresChoosingItSeparatelyAndNeverFallsBackToFirst() {
        open()
        choose(0, notes.label, reader.label)
        ui.onNodeWithText("开始时打开").performScrollTo().performClick()
        ui.onNodeWithText(reader.label).performClick()
        ui.runOnIdle { assertNull(goal) }
        start().performClick()
        ui.runOnIdle { assertEquals(reader, target) }
        choose(0, reader.label)
        start().performClick()
        ui.runOnIdle {
            assertEquals(GuideGrant(apps = setOf(notes.pkg)), goal)
            assertNull(target)
        }
    }
}
