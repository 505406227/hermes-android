package app.hermes.android

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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

    private fun assertGuideDecluttered() {
        ui.onNodeWithTag("connection-guide").assertDoesNotExist()
        ui.onNodeWithTag("welcome-tutorial").assertDoesNotExist()
        ui.onNodeWithText("选择连接方式").assertDoesNotExist()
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
        assertGuideDecluttered()
        restoration.emulateSavedInstanceStateRestore()
        address.performScrollTo().assertTextContains("https://guide.invalid")
        ui.runOnIdle { assertTrue(discoveries.isEmpty()) }
        assertGuideDecluttered()
        ui.onNodeWithTag("login-continue").performScrollTo().performClick()
        val retry = ui.onNodeWithTag("login-retry")
        retry.performScrollTo().assertIsEnabled()
        assertGuideDecluttered()
        ui.runOnIdle { assertEquals(listOf("https://guide.invalid/"), discoveries) }
        retry.performScrollTo().performClick()
        ui.onNodeWithTag("login-username").performScrollTo().performTextReplacement("fixture")
        ui.onNodeWithTag("login-password").performScrollTo().performTextReplacement("synthetic")
        ui.onNodeWithText("显示").performScrollTo().performClick()
        ui.onNodeWithText("隐藏").assertExists()
        assertGuideDecluttered()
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
        assertGuideDecluttered()
        ui.onNodeWithText("服务器").performScrollTo().performClick()
        assertGuideDecluttered()
        ui.onNodeWithText("本地").performScrollTo().performClick()
        assertGuideDecluttered()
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
        assertGuideDecluttered()
        restoration.emulateSavedInstanceStateRestore()
        assertGuideDecluttered()
        ui.onNodeWithTag("local-error").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, retries) }
        ui.onNodeWithText("重新连接").performScrollTo().performClick()
        val model = ui.onNodeWithTag("local-model")
        model.performScrollTo().performTextReplacement("fixture-model")
        assertGuideDecluttered()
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
        assertGuideDecluttered()
        address.performScrollTo().performTextReplacement("https://guide.invalid")
        ui.runOnIdle { language = HermesLocale.AR }
        assertGuideDecluttered()
        address.performScrollTo().assertTextContains("https://guide.invalid")
        ui.runOnIdle { assertTrue(discoveries.isEmpty()) }
        ui
            .onNodeWithTag("login-continue")
            .performScrollTo()
            .assertTextContains("اتصال")
            .performClick()
        ui.onNodeWithTag("login-username").performScrollTo().performTextReplacement("fixture")
        ui.onNodeWithTag("login-password").performScrollTo().performTextReplacement("synthetic")
        ui.onNodeWithText("إظهار").performScrollTo().performClick()
        ui.onNodeWithText("إخفاء").assertExists()
        assertGuideDecluttered()
        ui.runOnIdle { language = HermesLocale.EN }
        ui.onNodeWithText("Hide").assertExists()
        ui.onNodeWithText("Show").assertDoesNotExist()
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
        assertGuideDecluttered()
        ui.runOnIdle { language = HermesLocale.EN }
        assertGuideDecluttered()
        ui.onNodeWithText("Local").assertExists()
        ui.onNodeWithText("Server").assertExists()
        field.performScrollTo().assertTextContains("fixture-model")
        ui.runOnIdle { assertEquals("fixture-model", model) }
    }
}
