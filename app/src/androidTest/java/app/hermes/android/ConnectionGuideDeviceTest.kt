package app.hermes.android

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ConnectionGuideDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun openGuide(mode: String) {
        ui.onNodeWithText("选择连接方式").assertDoesNotExist()
        ui
            .onNodeWithTag("connection-guide")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        ui.onNodeWithTag("connection-guide-$mode").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("按需开启手机能力").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("welcome-tutorial").assertDoesNotExist()
    }

    private fun closeGuide() {
        ui.onNodeWithText("收起入门指南").performScrollTo().performClick()
        ui.onNodeWithText("按需开启手机能力").assertDoesNotExist()
    }

    @Test
    fun serverDiscoveryRetryAndPasswordStayUnderUserControl() {
        val discoveries = mutableListOf<String>()
        var attempts = 0
        var matched = false
        lateinit var dispatcher: OnBackPressedDispatcher
        val restoration = StateRestorationTester(ui)
        restoration.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            HermesTheme {
                var welcome by rememberSaveable { mutableStateOf(true) }
                if (welcome) {
                    ProjectWelcome(0, onContinue = { local -> welcome = local })
                } else {
                    NousLoginScreen(
                        sharedCount = 0,
                        initialError = null,
                        activeServer = null,
                        servers = emptyList(),
                        onSelectServer = { error("No saved server") },
                        onRemoveServer = { error("No saved server") },
                        onDevice = { error("Unexpected switch") },
                        signIn = { error("Unexpected browser login") },
                        onCancel = { error("Unexpected cancellation") },
                        onSignedIn = { error("Unexpected login") },
                        discoverProviders = { server ->
                            discoveries += server.originKey
                            if (discoveries.size == 1) error("Synthetic discovery failure")
                            listOf(DashboardAuthProviderOption("password", "Password", true))
                        },
                        signInWithPassword = { _, _, name, secret ->
                            attempts++
                            matched = name == "fixture" && secret.contentEquals("synthetic".toCharArray())
                            "模拟登录失败"
                        },
                    )
                }
            }
        }
        ui.onNodeWithTag("welcome-remote").performScrollTo().performClick()
        val address = ui.onNodeWithTag("login-address")
        address.performScrollTo().performTextReplacement("https://guide.invalid")
        openGuide("remote")
        restoration.emulateSavedInstanceStateRestore()
        address.performScrollTo().assertTextContains("https://guide.invalid")
        ui.runOnIdle { assertTrue(discoveries.isEmpty()) }
        openGuide("remote")
        closeGuide()
        ui.onNodeWithTag("login-continue").performScrollTo().performClick()
        val retry = ui.onNodeWithTag("login-retry")
        retry.performScrollTo().assertIsEnabled()
        openGuide("remote")
        closeGuide()
        ui.runOnIdle { assertEquals(listOf("https://guide.invalid/"), discoveries) }
        retry.performScrollTo().performClick()
        ui.onNodeWithTag("login-username").performScrollTo().performTextReplacement("fixture")
        ui.onNodeWithTag("login-password").performScrollTo().performTextReplacement("synthetic")
        ui.onNodeWithText("显示").performScrollTo().performClick()
        ui.onNodeWithText("隐藏").assertExists()
        openGuide("remote")
        ui.onNodeWithText("显示").assertExists()
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onNodeWithTag("connection-guide-remote").assertDoesNotExist()
        ui.onNodeWithTag("login-username").performScrollTo().assertTextContains("fixture")
        ui.runOnIdle {
            assertEquals(List(2) { "https://guide.invalid/" }, discoveries)
            assertEquals(0, attempts)
        }
        ui.onNodeWithText("密码登录").performScrollTo().performClick()
        ui.onNodeWithText("模拟登录失败").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(matched)
            assertEquals(1, attempts)
        }
        openGuide("remote")
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onNodeWithText("模拟登录失败").assertExists()
        ui.runOnIdle { dispatcher.onBackPressed() }
        address.performScrollTo().assertTextContains("https://guide.invalid")
        ui.onNodeWithTag("login-password").assertDoesNotExist()
        ui.runOnIdle { assertEquals(1, attempts) }
    }

    @Test
    fun switchingConnectionModesCollapsesTheGuideAndKeepsTheFormLocal() {
        var switches = 0
        ui.setContent {
            HermesTheme {
                var local by rememberSaveable { mutableStateOf(true) }
                var model by rememberSaveable { mutableStateOf("") }
                PhoneEntrySurface(standalone = true, showAbout = true, leave = { error("Unexpected exit") }) { about ->
                    ConnectionHeader(local = local, enabled = true, onAbout = about) {
                        switches++
                        local = !local
                    }
                    if (local) LocalModelChoice(model, emptyList(), false) { model = it }
                }
            }
        }
        val model = ui.onNodeWithTag("local-model")
        model.performScrollTo().performTextReplacement("fixture")
        openGuide("local")
        ui.onNodeWithText("服务器").performScrollTo().performClick()
        ui.onNodeWithTag("connection-guide-local").assertDoesNotExist()
        ui.onNodeWithTag("connection-guide-remote").assertDoesNotExist()
        openGuide("remote")
        ui.onNodeWithText("本地").performScrollTo().performClick()
        ui.onNodeWithTag("connection-guide-remote").assertDoesNotExist()
        model.performScrollTo().assertTextContains("fixture")
        ui.runOnIdle { assertEquals(2, switches) }
    }

    @Test
    fun localRecoveryAndModelEditingKeepTheGuideOptional() {
        var retries = 0
        val restoration = StateRestorationTester(ui)
        restoration.setContent {
            HermesTheme {
                var welcome by rememberSaveable { mutableStateOf(true) }
                if (welcome) {
                    ProjectWelcome(0, onContinue = { local -> welcome = !local })
                } else {
                    val unexpected: () -> Unit = { error("Unexpected switch") }
                    PhoneEntrySurface(standalone = true, showAbout = true, leave = unexpected) { openAbout ->
                        Column {
                            ConnectionHeader(local = true, enabled = true, onAbout = openAbout, switch = unexpected)
                            var offline by rememberSaveable { mutableStateOf(true) }
                            if (offline) {
                                PhoneConnectionRecovery(
                                    problem = "closed",
                                    lostPhone = false,
                                    onRetry = {
                                        retries++
                                        offline = false
                                    },
                                    onRemote = unexpected,
                                )
                            } else {
                                var model by rememberSaveable { mutableStateOf("") }
                                LocalModelChoice(model, emptyList(), false) { model = it }
                            }
                        }
                    }
                }
            }
        }
        ui.onNodeWithTag("welcome-local").performScrollTo().performClick()
        ui.onNodeWithTag("local-error").performScrollTo().assertIsDisplayed()
        openGuide("local")
        restoration.emulateSavedInstanceStateRestore()
        openGuide("local")
        closeGuide()
        ui.onNodeWithTag("local-error").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, retries) }
        ui.onNodeWithText("重新连接").performScrollTo().performClick()
        val model = ui.onNodeWithTag("local-model")
        model.performScrollTo().performTextReplacement("fixture-model")
        openGuide("local")
        closeGuide()
        model.performScrollTo().assertTextContains("fixture-model")
        ui.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun changingLanguageInsideTheRemoteGuideKeepsTheAddressAndWaitsForConnect() {
        var language by mutableStateOf(HermesLocale.EN)
        val discoveries = mutableListOf<String>()
        ui.setContent {
            ProvideHermesLocaleLayoutDirection(language) {
                HermesTheme {
                    NousLoginScreen(
                        sharedCount = 0,
                        initialError = null,
                        activeServer = null,
                        servers = emptyList(),
                        onSelectServer = { error("No saved server") },
                        onRemoveServer = { error("No saved server") },
                        onDevice = { error("Unexpected switch") },
                        signIn = { error("Unexpected external sign-in") },
                        onCancel = { error("Unexpected cancellation") },
                        onSignedIn = { error("Unexpected sign-in") },
                        discoverProviders = { server ->
                            discoveries += server.originKey
                            listOf(DashboardAuthProviderOption("password", "Password", true))
                        },
                        signInWithPassword = { _, _, _, _ -> error("Unexpected sign-in") },
                    )
                }
            }
        }
        val address = ui.onNodeWithTag("login-address")
        val toggle = ui.onNodeWithTag("connection-guide")
        val hint = ui.onNodeWithTag("connection-guide-remote")
        assertEquals("Collapsed", toggle.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        address.performScrollTo().performTextReplacement("https://guide.invalid")
        toggle.performScrollTo().performClick()
        hint.performScrollTo().assertTextContains("Tap Connect", substring = true)
        ui.runOnIdle { language = HermesLocale.AR }
        assertEquals("موسع", toggle.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        hint.performScrollTo().assertTextContains("أدخل عنوان خادم Hermes", substring = true)
        ui.onNodeWithText("اختر طريقة الاتصال").performScrollTo().assertIsDisplayed()
        address.performScrollTo().assertTextContains("https://guide.invalid")
        ui.runOnIdle { assertTrue(discoveries.isEmpty()) }
        toggle.performScrollTo().performClick()
        hint.assertDoesNotExist()
        ui
            .onNodeWithTag("login-continue")
            .performScrollTo()
            .assertTextContains("اتصال")
            .performClick()
        ui.onNodeWithTag("login-username").performScrollTo().performTextReplacement("fixture")
        ui.onNodeWithTag("login-password").performScrollTo().performTextReplacement("synthetic")
        ui.onNodeWithText("إظهار").performScrollTo().performClick()
        ui.onNodeWithText("إخفاء").assertExists()
        toggle.performScrollTo().performClick()
        ui.onNodeWithText("إظهار").assertExists()
        ui.runOnIdle { language = HermesLocale.EN }
        ui.onNodeWithText("Show").assertExists()
        ui.onNodeWithText("Hide").assertDoesNotExist()
        ui.onNodeWithTag("login-username").performScrollTo().assertTextContains("fixture")
        ui.runOnIdle { assertEquals(listOf("https://guide.invalid/"), discoveries) }
    }

    @Test
    fun theLocalGuideFollowsTheLanguageWithoutChangingTheModelOrTheSelectedConnection() {
        var language by mutableStateOf(HermesLocale.AR)
        var model by mutableStateOf("")
        ui.setContent {
            ProvideHermesLocaleLayoutDirection(language) {
                HermesTheme {
                    PhoneEntrySurface(standalone = true, showAbout = true, leave = { error("Unexpected exit") }) { about ->
                        ConnectionHeader(local = true, enabled = true, onAbout = about) { error("Unexpected switch") }
                        LocalModelChoice(model, emptyList(), false) { model = it }
                    }
                }
            }
        }
        val field = ui.onNodeWithTag("local-model")
        field.performScrollTo().performTextReplacement("fixture-model")
        val toggle = ui.onNodeWithTag("connection-guide")
        toggle.performScrollTo().assertTextContains("دليل البدء").performClick()
        ui.onNodeWithTag("connection-guide-local").performScrollTo().assertTextContains("اختر مزوّد النموذج", substring = true)
        ui.runOnIdle { language = HermesLocale.EN }
        ui.onNodeWithTag("connection-guide-remote").assertDoesNotExist()
        ui.onNodeWithTag("connection-guide-local").performScrollTo().assertTextContains("Choose a model provider", substring = true)
        ui.onNodeWithText("Local").assertExists()
        ui.onNodeWithText("Server").assertExists()
        toggle.performScrollTo().assertTextContains("Hide quick start").performClick()
        field.performScrollTo().assertTextContains("fixture-model")
        ui.runOnIdle { assertEquals("fixture-model", model) }
    }
}
