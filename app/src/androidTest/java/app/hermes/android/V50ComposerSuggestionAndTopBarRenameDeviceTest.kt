package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/**
 * Verifies v50 #128 4-state inline empty-input prompt suggestion and in-place TopBar title rename morph.
 */
class V50ComposerSuggestionAndTopBarRenameDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun topBarRenameMorphSavesRevertsCancelsAndStaysInertWithoutCallback() {
        var title by mutableStateOf("周报整理")
        val renameCalls = mutableListOf<String>()
        var failNext = false
        var renameCallback by mutableStateOf<(suspend (String) -> Result<Unit>)?>(null)
        renameCallback = { next ->
            renameCalls += next
            if (failNext) {
                Result.failure(IllegalStateException("保存失败，请重试"))
            } else {
                title = next
                Result.success(Unit)
            }
        }

        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    Column(Modifier.fillMaxWidth()) {
                        TopBar(
                            title = title,
                            instance = "本机",
                            onOpenSidebar = {},
                            onSearch = {},
                            onBackToMessages = null,
                            minimal = false,
                            splitOpen = false,
                            onToggleSplit = null,
                            compactHeight = false,
                            botLabel = "助手",
                            execution = null,
                            botIdentity = null,
                            onRenameTitle = renameCallback,
                            overflow = {},
                        )
                        Text("会话正文")
                    }
                }
            }
        }

        // Tap title -> morphs in-place into single-line edit pill.
        ui.onNodeWithText("周报整理").performClick()
        ui.onNodeWithTag("topbar-inline-rename").assertIsDisplayed()
        ui.onNodeWithTag("topbar-rename-confirm").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithTag("topbar-rename-cancel").assertIsDisplayed()

        // Blank disables confirm.
        ui.onNodeWithTag("topbar-inline-rename").performTextClearance()
        ui.onNodeWithTag("topbar-rename-confirm").assertIsNotEnabled()

        // Cancel reverts cleanly without RPC.
        ui.onNodeWithTag("topbar-inline-rename").performTextInput("不会保存")
        ui.onNodeWithTag("topbar-rename-cancel").performClick()
        ui.onNodeWithText("周报整理").assertIsDisplayed()
        ui.runOnIdle { assertTrue(renameCalls.isEmpty()) }

        // Equal trimmed title closes cleanly without RPC.
        ui.onNodeWithText("周报整理").performClick()
        ui.onNodeWithTag("topbar-inline-rename").performTextReplacement("  周报整理  ")
        ui.onNodeWithTag("topbar-rename-confirm").performClick()
        ui.onNodeWithText("周报整理").assertIsDisplayed()
        ui.runOnIdle { assertTrue(renameCalls.isEmpty()) }

        // Failure keeps draft inside inline box with error message.
        failNext = true
        ui.onNodeWithText("周报整理").performClick()
        ui.onNodeWithTag("topbar-inline-rename").performTextReplacement("季度总结")
        ui.onNodeWithTag("topbar-rename-confirm").performClick()
        ui.waitForIdle()
        ui.onNodeWithTag("topbar-inline-rename").assertIsDisplayed()
        ui.onNodeWithTag("topbar-rename-error").assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf("季度总结"), renameCalls) }

        // Success updates title and morphs back.
        failNext = false
        ui.onNodeWithTag("topbar-rename-confirm").performClick()
        ui.waitForIdle()
        ui.onNodeWithText("季度总结").assertIsDisplayed()
        ui.onNodeWithTag("topbar-inline-rename").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf("季度总结", "季度总结"), renameCalls) }

        // When onRenameTitle == null, title is inert and opens no modal or editor.
        ui.runOnIdle { renameCallback = null }
        ui.waitForIdle()
        ui.onNodeWithText("季度总结").performClick()
        ui.onNodeWithTag("topbar-inline-rename").assertDoesNotExist()
        ui.onNodeWithText("当前对话").assertDoesNotExist()
    }

    @Test
    fun composerInlineSuggestionFollowsExactFourStateContract() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "v50-sug-${UUID.randomUUID()}"
        val prefs: SharedPreferences = ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val socket = NativeGatewaySocket(1_000L, profile = "default")
        val conn = NativeGatewayConnection(socket, NativeChatContract.SessionAuthority, receivePrompts = false)
        try {
            val api = Api(ctx, "https://v50.test.invalid/".toHttpUrl())
            val state = ChatState()
            val session =
                SessionState("local").apply {
                    sessionId = "sid-v50"
                    botProfile = "default"
                }
            state.logged = true
            state.sessions[session.key] = session
            state.order += session.key
            state.currentKey = session.key
            val sprint =
                SprintWorkspaceController(
                    context = ctx,
                    api = api,
                    accountKey = "v50-acct",
                    scope = scope,
                    currentAuthGeneration = { state.authGeneration },
                    isLogged = { state.logged },
                )
            val wave2 =
                Wave2WorkspaceController(
                    context = ctx,
                    api = api,
                    sprint = sprint,
                    accountKey = "v50-acct",
                    scope = scope,
                    currentAuthGeneration = { state.authGeneration },
                    isLogged = { state.logged },
                    isProfileAllowed = { true },
                    directoryGrant = { 1L },
                )
            val profiles =
                BotProfileStore(
                    BotProfileClient { _, _, _ -> error("offline") },
                    { NativeProfileDirectory("default", listOf("default")) },
                )
            val access = TaskAccess(api, state, profiles, sprint)
            val owner =
                SessionActionOwner(
                    controller = sprint,
                    session = session,
                    profile = "default",
                    auth = state.authGeneration,
                    prefs = prefs,
                    onUnauthorized = {},
                    current = { true },
                )
            val suggestionText = "帮我把昨天的会议纪要整理成三条行动项"
            var activeTurn: SuggestionTrack.Turn? =
                SuggestionTrack.Turn(
                    id = "turn-1",
                    admission = NativeAdmission("adm-1", 1),
                    completed = true,
                    text = suggestionText,
                )
            val lease = SuggestionLease(conn) { activeTurn }
            val candidate = PromptSuggestion(lease = lease, permitted = { true })
            session.suggestion = candidate
            val sent = mutableListOf<String>()
            val nativeActions =
                NativeComposerActions(
                    owner = owner,
                    access = access,
                    state = state,
                    uploadOwner = NativeUploadOwner("v50-acct", "default"),
                    store = ComposerAttachmentStore(ctx),
                    controller = sprint,
                    wave = wave2,
                    onUnauthorized = {},
                    reviewAvailable = { true },
                    followReplacement = {},
                    features = { HermesFeatures() },
                )
            val queueActions =
                ComposerQueueActions(
                    enqueue = {},
                    steerInput = { _, _ -> },
                    resume = {},
                    move = { _, _ -> },
                    edit = { _, _ -> },
                    remove = {},
                    toComposer = {},
                    steerCard = { _, _ -> },
                    dragging = {},
                )

            ui.setContent {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = queueActions,
                            runningInput = RunningInput.Queue,
                            onSend = { sent += it },
                            onStop = {},
                            nativeActions = nativeActions,
                            allowSend = true,
                            allowDraft = true,
                            voiceAction = VoiceCaptureAction(sendFinal = false, start = {}),
                        )
                    }
                }
            }
            ui.runOnIdle {
                conn.inbox.trySend(JSONObject().put("type", "gateway.ready"))
                scope.launch { candidate.listen() }
            }
            ui.waitUntil(3_000L) { candidate.text == suggestionText }
            ui.waitForIdle()

            // State 1: unfocused & empty -> placeholder shown, NO "填入" pill, Send enabled with suggestion label.
            ui.onNodeWithText(suggestionText).assertIsDisplayed()
            ui.onNodeWithTag("prompt-suggestion").assertDoesNotExist()
            ui.onNodeWithContentDescription("发送建议内容").assertIsDisplayed().assertIsEnabled()

            // State 2: focused & empty -> tight "填入" pill appears inside BasicTextField, Mic restored.
            ui.onNodeWithTag("composer-text").performClick()
            ui.waitForIdle()
            ui.onNodeWithTag("prompt-suggestion").assertIsDisplayed()
            ui.onNode(hasText("填入") and hasClickAction().not(), useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithContentDescription("语音输入").assertIsDisplayed()

            // State 3: tap "填入" -> fills draft inside BasicTextField, hides pill, shows Send.
            ui.onNodeWithTag("prompt-suggestion").performClick()
            ui.waitForIdle()
            ui.runOnIdle { assertEquals(suggestionText, session.input) }
            ui.onNodeWithTag("prompt-suggestion").assertDoesNotExist()
            ui.onNodeWithContentDescription("发送").assertIsDisplayed().assertIsEnabled()
            assertTrue(sent.isEmpty())
            activeTurn = null
        } finally {
            conn.close()
            scope.cancel()
            prefs.edit().clear().commit()
        }
    }
}
