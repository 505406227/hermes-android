package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ToolLocationsDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val locale = mutableStateOf(HermesLocale.ZH_CN)
    private val tool = Part.Tool("same", "terminal", "completed", "", "ok", 0, false, device = ToolDevice.User)
    private val host = tool.copy(callId = "host", device = null)
    private val remote = tool.copy(callId = "remote", name = "computer_use", device = ToolDevice.User)

    private fun badge(
        device: ToolDevice,
        mixed: Boolean = false,
    ) = ui.onNodeWithText(device.label(context, locale.value, mixed), useUnmergedTree = true)

    private fun assertCompleteBadge(
        device: ToolDevice,
        mixed: Boolean = false,
    ) {
        val layouts = mutableListOf<TextLayoutResult>()
        badge(device, mixed).assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val result = layouts.single()
        val text = device.label(context, locale.value, mixed)
        val detail =
            "badge=$text size=${result.size} max=${result.layoutInput.constraints.maxWidth} " +
                "paragraph=${result.multiParagraph.width} left=${result.getLineLeft(0)} right=${result.getLineRight(0)} " +
                "bottom=${result.getLineBottom(0)} end=${result.getLineEnd(0, visibleEnd = true)}"
        assertEquals(detail, 1, result.lineCount)
        assertEquals(detail, text.length, result.getLineEnd(0, visibleEnd = true))
        assertTrue(detail, !result.hasVisualOverflow && !result.isLineEllipsized(0))
        assertTrue(detail, result.getLineLeft(0) >= 0f && result.getLineRight(0) <= result.size.width)
        assertTrue(detail, result.getLineBottom(0) <= result.size.height)
    }

    @Test
    fun onlyKnownDevicesAreMarkedOnApprovalCardsAtLargeFontScale() {
        val prompt = mutableStateOf(Part.Approval("approval", "测试命令", "", listOf("once", "deny"), toolName = "terminal"))
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = locale.value) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density, 1.5f),
                    ) {
                        Column(Modifier.width(280.dp)) {
                            ApprovalCard(LocalPalette.current, prompt.value, busy = false) {}
                        }
                    }
                }
            }
        }
        ui.onAllNodesWithText(ToolDevice.User.label(context, locale.value, false)).assertCountEquals(0)
        ui.runOnIdle { prompt.value = prompt.value.copy(device = ToolDevice.User) }
        assertCompleteBadge(ToolDevice.User)
        ui.runOnIdle { locale.value = HermesLocale.AR }
        ui.onNodeWithText("جهازك").assertIsDisplayed()
        ui.onAllNodesWithText("Your device").assertCountEquals(0)
    }

    @Test
    fun languageChangesUpdateTheVisibleAndSpokenMcpActionInPlace() {
        val call = host.copy(name = "mcp__Office_1__phone_act", preview = """{"action":"click"}""")
        ui.setContent {
            ProvideHermesLocaleLayoutDirection(effectiveLocale = locale.value) {
                HermesTheme { ToolBlock(LocalPalette.current, call) {} }
            }
        }
        for (language in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            ui.runOnIdle { locale.value = language }
            val label = requireNotNull(call.mcpLabel(context, language))
            ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            val stateLabel = toolDisplayStateLabel(call, context.forHermesLocale(language).resources)
            val spoken = toolHeaderDescription(context, language, label, null, stateLabel)
            ui.onNodeWithContentDescription(spoken).assertIsDisplayed()
        }
    }

    @Test fun aSplitRequestEnrichesTheCachedResultWithoutGrowingTheOfflineTranscript() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE transcript_previews (stored_id TEXT UNIQUE NOT NULL, page TEXT NOT NULL, bytes INTEGER NOT NULL)")
            val store = AndroidSessionSearchDb(db)
            val reads = TranscriptPreviewReads.forOwner("fixture-${System.nanoTime()}")
            val rows =
                listOf(
                    SessionMessage("tool", "done", toolCallId = "same", serverId = 20),
                    SessionMessage("assistant", "answer", serverId = 21),
                )
            val request = SessionMessage("assistant", "", serverId = 19, toolDevices = mapOf("same" to ToolRoute.Terminal))
            val initial = reads.begin("session", 0)
            initial.pass.next = store.recordTranscriptPage(initial, rows, true)
            assertNull(
                store
                    .readTranscriptPreview("session")!!
                    .messages
                    .first()
                    .toolDevice,
            )
            store.recordTranscriptPage(reads.begin("session", 2), listOf(request, rows.first()), false)
            val saved = store.readTranscriptPreview("session")!!
            assertEquals(listOf(20L, 21L), saved.messages.map { it.serverId })
            assertEquals(ToolDevice.User, saved.messages.first().toolDevice)
            assertEquals("terminal", saved.messages.first().toolName)
            assertEquals("answer", saved.messages.last().content)
            assertTrue(saved.hasMore)
        }
    }

    @Test fun mixedSummaryFitsLargeTypeAndExpandsToIndividualLocations() {
        val failed = host.copy(status = "failed", failed = true)
        val shape = buildLiveProcessShape(LiveTurn(), listOf(tool, failed, remote))
        val group = requireNotNull(buildLiveFoldedRow(emptyList(), shape, mutableMapOf()).header(0))
        val open = mutableStateOf(false)
        val locations = ToolLocations { (id, name) -> id == tool.callId && name == tool.name }
        ui.setContent {
            ProvideHermesLocaleLayoutDirection(effectiveLocale = locale.value) {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, 1.55f),
                    LocalToolLocations provides locations,
                ) {
                    HermesTheme {
                        Column(Modifier.width(268.dp)) {
                            val p = LocalPalette.current
                            ProcessSummary(p, group, open.value) { open.value = !open.value }
                            if (open.value) {
                                ToolBlock(p, tool) {}
                                ToolBlock(p, failed) {}
                                ToolBlock(p, remote) {}
                            }
                        }
                    }
                }
            }
        }
        for ((language, collapsed, expanded) in listOf(
            Triple(HermesLocale.ZH_CN, "已折叠", "已展开"),
            Triple(HermesLocale.EN, "Collapsed", "Expanded"),
            Triple(HermesLocale.AR, "مطوي", "موسّع"),
        )) {
            ui.runOnIdle {
                locale.value = language
                open.value = false
            }
            assertCompleteBadge(ToolDevice.Phone, true)
            val localizedResources = context.forHermesLocale(language).resources
            val summary = ui.onNodeWithText(group.processSummaryText(localizedResources, language))
            summary.assert(hasStateDescription(collapsed)).performClick()
            summary.assert(hasStateDescription(expanded))
            val detail =
                toolHeaderDescription(
                    localizedResources,
                    language,
                    failed.action().title(localizedResources),
                    null,
                    toolDisplayStateLabel(failed, localizedResources),
                )
            ui.onNodeWithContentDescription(detail).assertIsDisplayed()
            ui
                .onAllNodesWithText(ToolDevice.Phone.label(localizedResources, true), useUnmergedTree = true)
                .assertCountEquals(0)
            assertCompleteBadge(ToolDevice.Phone)
            assertCompleteBadge(ToolDevice.User)
            val spoken =
                toolHeaderDescription(
                    localizedResources,
                    language,
                    tool.action().title(localizedResources),
                    ToolDevice.Phone,
                    toolDisplayStateLabel(tool, localizedResources),
                )
            ui.onNodeWithContentDescription(spoken).assertIsDisplayed()
        }
    }

    @Test fun receiptFollowsTheReadableAccountSessionAndExactToolWithoutAssistAccess() {
        val prefs = "test-tool-locations-${System.nanoTime()}"
        val isolated =
            object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ) = context.getSharedPreferences(if (name == "phone_tool_receipts") prefs else name, mode)
            }
        val origin = "https://history.invalid/".toHttpUrl()
        val api = Api(isolated, origin)

        fun account(id: String) = DashboardAccount(api, AccountStorageScope.forAccount(origin, NativeAccountIdentity(id, "test")), id)
        val owner = account("reader")
        val active = mutableStateOf<DashboardAccount?>(owner)
        val stored = mutableStateOf("first")
        val profile = mutableStateOf("default")
        val turn = phoneTurn("epoch", "turn", 1L)
        val liveTool = tool.copy(deviceTurn = turn)
        val row = SubagentTimelineMessage(ChatMsg("assistant", listOf(liveTool)))
        val history = mutableStateOf(listOf(row))
        val visible = mutableStateOf(true)
        try {
            ui.setContent {
                if (visible.value) {
                    CompositionLocalProvider(LocalContext provides isolated) {
                        HermesTheme {
                            val locations =
                                rememberToolLocations(active.value, profile.value, stored.value, null, history.value, emptyList())
                            val displayed =
                                history.value
                                    .first()
                                    .message.parts
                                    .single() as Part.Tool
                            DeviceBadge(LocalPalette.current, locations.resolve(displayed.target()))
                        }
                    }
                }
            }
            badge(ToolDevice.User).assertIsDisplayed()

            fun start(
                name: String,
                turn: Long = 1L,
            ) = phoneToolExecution(
                isolated,
                owner.storage.identity,
                "default",
                PhoneCallScope("first", "epoch", NativeAdmission("turn", turn)),
                tool.callId,
                name,
            )
            ui.runOnIdle { start("patch")(true) }
            badge(ToolDevice.User).assertIsDisplayed()
            val stop = ui.runOnIdle { start(tool.name) }
            badge(ToolDevice.Phone).assertIsDisplayed()
            ui.runOnIdle { stop(false) }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle { start(tool.name)(true) }
            badge(ToolDevice.Phone).assertIsDisplayed()
            ui.runOnIdle { active.value = account("other") }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle {
                active.value = owner
                stored.value = "second"
            }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle {
                stored.value = "first"
                profile.value = "other"
            }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle {
                profile.value = "default"
                history.value = listOf(row, row)
            }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle {
                history.value = listOf(row)
                active.value = null
            }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle { active.value = owner }
            badge(ToolDevice.Phone).assertIsDisplayed()

            fun storedTool(id: Long?) =
                listOf(
                    SubagentTimelineMessage(
                        ChatMsg(
                            "assistant",
                            listOf(tool.copy(serverMessageId = id)),
                            serverId = id,
                        ),
                    ),
                )
            // Loading only a later desktop result must not inherit the earlier label.
            ui.runOnIdle { history.value = storedTool(28L) }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle {
                phoneResultRows(
                    isolated,
                    owner.storage.identity,
                    "default",
                    PhoneCallScope("first", "epoch", NativeAdmission("turn", 1L)),
                    listOf(8L, 9L, 10L),
                )
                history.value = storedTool(9L)
            }
            badge(ToolDevice.Phone).assertIsDisplayed()
            ui.runOnIdle { history.value = storedTool(28L) }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle { history.value = storedTool(null) }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle {
                val desktop = tool.copy(deviceTurn = phoneTurn("epoch", "turn", 2L))
                history.value = listOf(SubagentTimelineMessage(ChatMsg("assistant", listOf(desktop))))
            }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle {
                history.value = storedTool(9L)
                start(tool.name, turn = 2L)(true)
            }
            badge(ToolDevice.Phone).assertIsDisplayed()
            ui.runOnIdle { history.value = storedTool(28L) }
            badge(ToolDevice.User).assertIsDisplayed()
            ui.runOnIdle { visible.value = false }
            ui.runOnIdle { visible.value = true }
            badge(ToolDevice.User).assertIsDisplayed()
        } finally {
            ui.runOnIdle { visible.value = false }
            ui.waitForIdle()
            context.deleteSharedPreferences(prefs)
        }
    }
}
