package app.hermes.android

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class BotProfileDraftDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun offlineModelEditSurvivesBackReopenAndAnotherDevicesChange() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val account = "draft-test-" + UUID.randomUUID()
        var offline = false
        var model = "original"
        var writes = 0
        var exits = 0
        var capabilityReads = 0
        lateinit var dispatcher: OnBackPressedDispatcher

        fun newStore() =
            BotProfileStore(
                client =
                    BotProfileClient { profile, operation, params ->
                        when (operation) {
                            "profiles.list" -> JSONObject().put("profiles", JSONArray().put(JSONObject().put("name", profile)))
                            "profiles.describe" ->
                                JSONObject()
                                    .put("name", profile)
                                    .put("description", "")
                                    .put("soul", "")
                                    .put("model", JSONObject().put("default", model).put("provider", "example"))
                            "config.get" -> JSONObject().put("value", "manual")
                            "profiles.configure" -> {
                                writes++
                                model = params.getString("model")
                                JSONObject().put("ok", true).put("applied", JSONObject().put("model", true))
                            }
                            else -> error(operation)
                        }
                    },
                loadDirectory = {
                    if (offline) throw ApiException("offline")
                    NativeProfileDirectory("review", listOf("review"))
                },
                cache = BotProfileCache(context, account),
            )
        val store = mutableStateOf(newStore())

        fun openModel() = ui.onNodeWithText("模型").performScrollTo().performClick()
        try {
            runBlocking { store.value.reload("review") }
            ui.setContent {
                dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                HermesTheme {
                    key(store.value) {
                        ProfileSettingsBot(
                            store = store.value,
                            profile = "review",
                            onBack = { exits++ },
                            onChanged = {},
                            onSelectProfile = {},
                            capabilities = ProfileCapabilitySnapshot(skills = emptyList()),
                            onShowCapabilities = { capabilityReads++ },
                        )
                    }
                }
            }
            openModel()
            ui.onNodeWithText("模型名称").performTextReplacement("my-draft")
            ui.runOnIdle { offline = true }
            ui.onNodeWithText("保存").performClick()
            ui.onNodeWithText("my-draft").assertExists()
            ui.onNodeWithText("保存").assertIsEnabled()
            ui.runOnIdle { dispatcher.onBackPressed() }
            ui.onNodeWithText("Bot 资料").assertExists()
            ui.runOnIdle {
                assertEquals(0, exits)
                assertEquals(0, capabilityReads)
                store.value.close()
                store.value = newStore()
            }
            openModel()
            ui.onNodeWithText("my-draft").assertExists()
            ui.runOnIdle {
                offline = false
                model = "from-another-device"
            }
            runBlocking { store.value.reload("review") }
            ui.onAllNodesWithText("保存").assertCountEquals(0)
            ui.onNodeWithText("核对").performClick()
            ui.onNodeWithText("from-another-device", substring = true).assertExists()
            ui.onNodeWithText("my-draft").assertExists()
            ui.runOnIdle { assertEquals(0, writes) }
            ui.onNodeWithText("保存").performClick()
            ui.onNodeWithText("Bot 资料").assertExists()
            ui.onNodeWithText("Bot 能力").performScrollTo().performClick()
            ui.onNodeWithText("暂无技能").assertExists()
            ui.runOnIdle { dispatcher.onBackPressed() }
            ui.onNodeWithText("Bot 资料").assertExists()
            ui.runOnIdle {
                assertEquals(1, capabilityReads)
                assertEquals(0, exits)
                assertEquals(1, writes)
                assertEquals("my-draft", model)
                assertNull(BotProfileCache(context, account).draft("review", BotProfileField.Model))
            }
        } finally {
            ui.runOnIdle { store.value.clear() }
        }
    }

    @Test
    fun forgottenProfileLosesItsSavedDraftAndAFreshLoginCannotReuseIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val account = "draft-test-" + UUID.randomUUID()
        val first = BotProfileCache(context, account)
        val field = BotProfileField.Soul
        val draft = BotFieldDraft("private", "", null, pending = true)
        first.saveDraft("one", field, draft)
        first.saveDraft("two", field, draft)
        first.forget("one")
        assertNull(first.draft("one", field))
        assertEquals(draft, first.draft("two", field))
        first.clear()
        val next = BotProfileCache(context, account)
        try {
            first.saveDraft("two", field, draft)
            assertNull(next.draft("two", field))
        } finally {
            next.clear()
        }
    }
}
