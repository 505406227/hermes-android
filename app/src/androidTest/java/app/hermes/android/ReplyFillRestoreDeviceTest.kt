package app.hermes.android

import android.view.KeyEvent
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Verifies PH10 manual reply-fill restoration (#1758): localized overflow menu entry,
 * positive ChatScreen wiring, isolated restriction & live policy revocation hiding,
 * and accurate CustomActions checks (live AccessibilityService insertion remains device-pending).
 */
@RunWith(AndroidJUnit4::class)
class ReplyFillRestoreDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun dismissMenu() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
    }

    private fun allCustomActionLabels(): Set<String> =
        ui
            .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
            .fetchSemanticsNodes()
            .flatMap { node ->
                node.config
                    .getOrElseNullable(SemanticsActions.CustomActions) { null }
                    ?.map { it.label }
                    .orEmpty()
            }.toSet()

    private fun syntheticAccount(): DashboardAccount {
        val origin = "https://synth-fill-${UUID.randomUUID()}.invalid".toHttpUrl()
        val identity = NativeAccountIdentity("synthfill", "synthetic")
        val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Offline synthetic")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }.build()
        val creds =
            object : NativeCredentialStore {
                private val current =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read() = current

                override fun write(credentials: NativeCredentials?) = error("Synthetic test must not persist")
            }
        val api = Api(origin, transport, HermesNativeAuth(origin, transport, creds))
        val scope = AccountStorageScope.forAccount(origin, identity)
        return DashboardAccount(api, scope, identity.userId)
    }

    @Test
    fun transcriptItemActionsExposesLocalizedFillActionAcrossLocalesAndInvokesOnce() {
        var locale by mutableStateOf(HermesLocale.ZH_CN)
        var fillClicks = 0
        val sample = ChatMsg(role = "assistant", parts = listOf(Part.Text("可以帮你整理这段回复。")), serverId = 11L)

        ui.setContent {
            ProvideHermesLocaleLayoutDirection(effectiveLocale = locale) {
                HermesTheme {
                    TranscriptItemActions(
                        message = sample,
                        keep = null,
                        share = null,
                        quote = null,
                        fillReply = { fillClicks++ },
                        modifier = Modifier.testTag("reply-more-test"),
                    )
                }
            }
        }

        ui.onNodeWithTag("reply-more-test").performClick()
        ui.onNodeWithText("填入其他应用").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(1, fillClicks) }

        ui.runOnIdle { locale = HermesLocale.EN }
        ui.onNodeWithTag("reply-more-test").performClick()
        ui.onNodeWithText("Fill in another app").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(2, fillClicks) }

        ui.runOnIdle { locale = HermesLocale.AR }
        ui.onNodeWithTag("reply-more-test").performClick()
        ui.onNodeWithText("إدراج في تطبيق آخر").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(3, fillClicks) }

        ui.runOnIdle { locale = HermesLocale.JA }
        ui.onNodeWithTag("reply-more-test").performClick()
        ui.onNodeWithText("Fill in another app").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(4, fillClicks) }
    }

    @Test
    fun chatScreenShowsFillActionWhenPermittedAndHidesOnRevokeOrRestrictedGuards() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val account = syntheticAccount()
        val prefs = account.storage.chatPreferences(context)
        val sessions = DashboardSessions.get(context)
        val field = DashboardSessions::class.java.getDeclaredField("account\$delegate").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val accountState = field.get(sessions) as MutableState<DashboardAccount?>
        var previousAccount: DashboardAccount? = null
        inst.runOnMainSync {
            previousAccount = accountState.value
            accountState.value = account
        }
        try {
            assertTrue(PhoneAssistPolicy(enabled = true, read = false, fill = true).save(prefs))
            val state = ChatState()
            val intake = AttachmentIntake(state, ComposerAttachmentStore(context)) { _, _ -> false }
            val queueActions =
                ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
            val reply = ChatMsg(role = "assistant", parts = listOf(Part.Text("可以填入的回答。")), serverId = 21L)
            val session =
                state.composer.apply {
                    botProfile = "synth-bot"
                    noMore = true
                    messages = listOf(reply)
                }
            var minimal by mutableStateOf(false)
            var boundAccount by mutableStateOf<DashboardAccount?>(account)

            ui.setContent {
                HermesTheme {
                    ChatScreen(
                        p = LocalPalette.current,
                        session = session,
                        access = ChatSessionAccess(minimal = minimal),
                        history =
                            ChatHistoryPaging(
                                loadScope = rememberCoroutineScope(),
                                loadPage = { _, _ -> null },
                                onRetryHistory = {},
                            ),
                        turns =
                            ChatTurnActions(
                                onSend = {},
                                onStop = {},
                                onRetry = {},
                                onSettled = {},
                                onTogglePart = { _, _ -> },
                                onApproval = { _, _, _ -> },
                                onClarify = { _, _, _ -> },
                            ),
                        composer =
                            ChatComposerSlice(
                                queue = ComposerQueue(),
                                queueActions = queueActions,
                                attachmentIntake = intake,
                                onSendDroppedPhoto = { _, _ -> false },
                            ),
                        accounts = ChatSurfaceAccountsSlice(phoneAssistAccount = boundAccount),
                    )
                }
            }

            // Positive: permitted + unrestricted exposes menu item & CustomAction.
            ui.waitForIdle()
            val positiveLabels = allCustomActionLabels()
            assertTrue("Expected 单独阅读 in $positiveLabels", "单独阅读" in positiveLabels)
            assertTrue("Expected 填入其他应用 in $positiveLabels", "填入其他应用" in positiveLabels)
            ui.onNodeWithTag("reply-more-21").assertIsDisplayed().performClick()
            ui.onNodeWithText("单独阅读").assertIsDisplayed()
            ui.onNodeWithText("填入其他应用").assertIsDisplayed()
            dismissMenu()

            // Negative 1 (isolated): live revoke fill -> disappears from menu and CustomActions.
            ui.runOnIdle { assertTrue(PhoneAssistPolicy(enabled = true, read = false, fill = false).save(prefs)) }
            ui.waitForIdle()
            val revokedLabels = allCustomActionLabels()
            assertTrue("Expected 单独阅读 in $revokedLabels", "单独阅读" in revokedLabels)
            assertFalse("Unexpected 填入其他应用 in $revokedLabels", "填入其他应用" in revokedLabels)
            ui.onNodeWithTag("reply-more-21").performClick()
            ui.onNodeWithText("单独阅读").assertIsDisplayed()
            ui.onNodeWithText("填入其他应用").assertDoesNotExist()
            dismissMenu()

            // Negative 2 (isolated): re-enable fill, set minimal = true.
            ui.runOnIdle {
                assertTrue(PhoneAssistPolicy(enabled = true, read = false, fill = true).save(prefs))
                minimal = true
            }
            ui.waitForIdle()
            assertFalse("填入其他应用" in allCustomActionLabels())
            ui.onNodeWithTag("reply-more-21").performClick()
            ui.onNodeWithText("单独阅读").assertIsDisplayed()
            ui.onNodeWithText("填入其他应用").assertDoesNotExist()
            dismissMenu()

            // Negative 3 (isolated): minimal = false, writePolicy = ReadOnly.
            ui.runOnIdle {
                minimal = false
                session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
            }
            ui.waitForIdle()
            assertFalse("填入其他应用" in allCustomActionLabels())
            ui.onNodeWithTag("reply-more-21").performClick()
            ui.onNodeWithText("单独阅读").assertIsDisplayed()
            ui.onNodeWithText("填入其他应用").assertDoesNotExist()
            dismissMenu()

            // Negative 4 (isolated): writePolicy = Writable, phoneAssistAccount = null.
            ui.runOnIdle {
                session.writePolicy = SessionWritePolicy.Writable
                boundAccount = null
            }
            ui.waitForIdle()
            assertFalse("填入其他应用" in allCustomActionLabels())
            ui.onNodeWithTag("reply-more-21").performClick()
            ui.onNodeWithText("单独阅读").assertIsDisplayed()
            ui.onNodeWithText("填入其他应用").assertDoesNotExist()
            dismissMenu()
        } finally {
            inst.runOnMainSync { accountState.value = previousAccount }
            prefs.edit().clear().commit()
            context.deleteSharedPreferences(account.storage.chatFile)
        }
    }
}
