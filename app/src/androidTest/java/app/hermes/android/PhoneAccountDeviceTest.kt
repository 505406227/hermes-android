package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.gateway.AccountChallenge
import app.hermes.android.gateway.AccountProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PhoneAccountDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun chooseCancelAndSignInOnlyOnce() {
        val active = mutableStateOf<AccountProvider?>(null)
        val result = CompletableDeferred<String>()
        var saved: String? = null
        var started = 0
        var finished = 0
        var tabs = 0
        var closed = 0
        ui.setContent {
            HermesTheme {
                val current = active.value
                if (current == null) {
                    PhoneAccountMenu(null) { active.value = it }
                } else {
                    PhoneAccountLogin(
                        current,
                        signIn = { provider, show ->
                            assertEquals(AccountProvider.Codex, provider)
                            started++
                            try {
                                show(AccountChallenge("TEST-1234", "https://auth.openai.com/codex/device"))
                                result.await()
                            } finally {
                                finished++
                            }
                        },
                        approved = {
                            saved = it
                            active.value = null
                        },
                        failed = { error(it) },
                        cancel = { active.value = null },
                        browser =
                            LoginBrowser { url, _ ->
                                assertEquals("https://auth.openai.com/codex/device", url.toString())
                                tabs++
                                LoginWindow(true) { closed++ }
                            },
                    )
                }
            }
        }
        ui.onNodeWithTag("account-menu").performClick()
        for (p in AccountProvider.entries) ui.onNodeWithText(p.label).assertIsDisplayed()
        ui.onNodeWithTag("account-openai-codex").performClick()
        ui.onNodeWithText("TEST-1234").assertIsDisplayed()
        ui.onNodeWithTag("account-open").assertIsDisplayed()
        ui.onNodeWithContentDescription("复制授权码").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, tabs) }
        ui.onNodeWithTag("account-open").performClick()
        ui.runOnIdle { assertEquals(1, tabs) }
        ui.onNodeWithTag("account-cancel").performClick()
        ui.onNodeWithTag("account-challenge").assertDoesNotExist()
        ui.runOnIdle { assertTrue(saved == null && finished == 1 && started == 1) }
        ui.runOnIdle { assertEquals(1, closed) }
        ui.onNodeWithTag("account-menu").performClick()
        ui.onNodeWithTag("account-openai-codex").performClick()
        ui.onNodeWithText("TEST-1234").assertIsDisplayed()
        ui.runOnIdle { result.complete("saved") }
        ui.onNodeWithTag("account-menu").assertIsDisplayed()
        ui.runOnIdle { assertTrue(saved == "saved" && finished == 2 && started == 2) }
    }

    @Test
    fun cancellationDuringBrowserConnectionPreventsALateLaunch() {
        val active = mutableStateOf(true)
        val connected = CompletableDeferred<Unit>()
        var connecting = 0
        var released = 0
        var launched = 0
        ui.setContent {
            if (active.value) {
                HermesTheme {
                    PhoneAccountLogin(
                        provider = AccountProvider.Nous,
                        signIn = { _, show ->
                            show(AccountChallenge("LAB-1234", "https://portal.nousresearch.com/device?user_code=LAB-1234"))
                            awaitCancellation()
                        },
                        approved = { error("Unexpected approval") },
                        failed = { error(it) },
                        cancel = { active.value = false },
                        browser =
                            LoginBrowser { _, _ ->
                                connecting++
                                try {
                                    connected.await()
                                } finally {
                                    released++
                                }
                                launched++
                                LoginWindow(true) {}
                            },
                    )
                }
            }
        }
        ui.onNodeWithTag("account-open").assertIsNotEnabled()
        ui.runOnIdle { assertEquals(1, connecting) }
        ui.onNodeWithTag("account-cancel").performClick()
        ui.onNodeWithTag("account-challenge").assertDoesNotExist()
        ui.runOnIdle { connected.complete(Unit) }
        ui.runOnIdle {
            assertEquals(1, released)
            assertEquals(0, launched)
        }
    }

    @Test
    fun nousOpensTheSuppliedLinkOnceAndOnlyGatewayApprovalCompletesLogin() {
        val active = mutableStateOf(true)
        val result = CompletableDeferred<String>()
        val supplied = "https://portal.nousresearch.com/device?user_code=LAB-1234"
        var saved: String? = null
        var opened = 0
        var closed = 0
        ui.setContent {
            if (active.value) {
                HermesTheme {
                    PhoneAccountLogin(
                        provider = AccountProvider.Nous,
                        signIn = { _, show ->
                            val challenge = AccountChallenge("LAB-1234", supplied)
                            show(challenge)
                            show(challenge)
                            result.await()
                        },
                        approved = {
                            saved = it
                            active.value = false
                        },
                        failed = { error(it) },
                        cancel = { active.value = false },
                        browser =
                            LoginBrowser { url, _ ->
                                assertEquals(supplied, url.toString())
                                opened++
                                LoginWindow(true) { closed++ }
                            },
                    )
                }
            }
        }
        ui.runOnIdle {
            assertEquals(1, opened)
            assertTrue(saved == null && closed == 0)
            result.complete("approved-by-lab")
        }
        ui.onNodeWithTag("account-challenge").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals("approved-by-lab", saved)
            assertEquals(1, closed)
        }
    }
}
