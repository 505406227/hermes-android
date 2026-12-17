package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.hermes.android.gateway.AccountChallenge
import app.hermes.android.gateway.AccountProvider
import kotlinx.coroutines.CompletableDeferred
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
                        approved = { saved = it; active.value = null },
                        failed = { error(it) },
                        cancel = { active.value = null },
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
        ui.onNodeWithTag("account-cancel").performClick()
        ui.onNodeWithTag("account-challenge").assertDoesNotExist()
        ui.runOnIdle { assertTrue(saved == null && finished == 1 && started == 1) }
        ui.onNodeWithTag("account-menu").performClick()
        ui.onNodeWithTag("account-openai-codex").performClick()
        ui.onNodeWithText("TEST-1234").assertIsDisplayed()
        ui.runOnIdle { result.complete("saved") }
        ui.onNodeWithTag("account-menu").assertIsDisplayed()
        ui.runOnIdle { assertTrue(saved == "saved" && finished == 2 && started == 2) }
    }
}
