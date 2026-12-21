package app.hermes.android

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Recreate the durable state left by a killed process. No folder grant or file IO. */
class PhoneSaveReviewDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun aRestoredSaveShowsBothNamesOnlyForTheOriginalAccountAndAcknowledgesThemTogether() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = app.getSharedPreferences("phone_file_backups", Context.MODE_PRIVATE)
        val key = UUID.randomUUID().toString()
        val owner = UUID.randomUUID().toString()
        val account = mutableStateOf("other-$owner")
        val stage = "stage:$key"
        val reason = "reason:$stage"
        val name = "Hermes-original-${key.take(8)}"
        try {
            check(
                prefs
                    .edit()
                    .putString(key, phoneTextDigest(owner))
                    .putString(stage, phoneTextDigest(owner))
                    .putString(reason, PhoneNameIssue.Unconfirmed.name)
                    .commit(),
            )
            ui.setContent { PhonePermissions.Present(account.value, "example.invalid") }
            ui.onNodeWithText(name, substring = true).assertDoesNotExist()
            ui.runOnIdle { account.value = owner }
            ui.onNodeWithText(name, substring = true).assertExists()
            ui.onNodeWithText("Hermes-$key.tmp", substring = true).assertExists()
            ui.onNodeWithText(PhoneNameIssue.Unconfirmed.message).assertExists()
            ui.runOnIdle { account.value = "other-$owner" }
            ui.onNodeWithText(name, substring = true).assertDoesNotExist()
            assertTrue(prefs.contains(reason))
            ui.runOnIdle { account.value = owner }
            ui.onNodeWithText("知道了").performClick()
            ui.onNodeWithText("请核对手机上的保存位置").assertDoesNotExist()
            assertFalse(prefs.contains(key) || prefs.contains(stage) || prefs.contains(reason))
        } finally {
            prefs
                .edit()
                .remove(key)
                .remove(stage)
                .remove(reason)
                .apply()
        }
    }
}
