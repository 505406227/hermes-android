package app.hermes.android

import android.app.Activity
import android.graphics.Bitmap
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class TranscriptShareDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val flow = TranscriptShareState()
    private val author = "Noura"
    private val entry = TranscriptEntry("message", author, false, "x".repeat(511) + "👋 نهاية")

    @Test
    fun previewKeepsKeyboardFocusOnImageChoicesWhenAnApprovedImageFinishesLoading() {
        val bytes = ByteArrayOutputStream()
        val bitmap = createBitmap(16, 16)
        try {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        } finally {
            bitmap.recycle()
        }
        val pending = CompletableDeferred<ByteArray>()
        val calls = AtomicInteger()
        val image =
            TranscriptImage({ true }, fromGroup = true) {
                calls.incrementAndGet()
                pending.await()
            }
        val attachment = entry.copy(text = "body", body = "body", files = listOf("pending.png"))
        val review = ExcerptSelection(null, listOf(TranscriptRound(listOf(attachment))))
        flow.format = TranscriptFormat.Picture
        flow.review(review) { true }
        lateinit var input: InputModeManager

        fun awaitText(label: String) {
            ui.waitUntil(timeoutMillis = 10_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        }

        try {
            ui.setContent {
                input = LocalInputModeManager.current
                HermesTheme {
                    ProvideHermesLocaleLayoutDirection(HermesLocale.EN) {
                        Column(Modifier.widthIn(max = 320.dp)) {
                            TranscriptPreview(review, flow, { _, _ -> image }, flow.outputFor(review))
                        }
                    }
                }
            }
            awaitText("Save file")
            val choose = ui.onNodeWithText("Choose images")
            choose.performScrollTo().performClick()
            awaitText("pending.png")
            ui.onNodeWithText("pending.png").performScrollTo().performClick()
            assertEquals(0, calls.get())
            ui.onNodeWithText("Load group images (1)").performClick()
            ui.waitUntil(timeoutMillis = 10_000) { calls.get() == 1 }
            ui.onNodeWithText("Save file").assertDoesNotExist()
            ui.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
            choose.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
            choose.assertIsFocused()
            pending.complete(bytes.toByteArray())
            awaitText("Save file")
            choose.assertIsDisplayed().assertIsFocused().performKeyInput {
                keyDown(Key.Enter)
                keyUp(Key.Enter)
            }
            awaitText("pending.png")
            ui.onNodeWithText("pending.png").assertIsOn()
            assertEquals(1, calls.get())
        } finally {
            pending.cancel()
        }
    }

    @Test
    fun theSingleToggleIncludesTheSpeakerAndTheWholeSurrogatePairAndTail() {
        val pick = TranscriptPick(listOf(entry), flow, { true }) { true }
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.AR) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density, 1.5f),
                    ) {
                        Column(Modifier.widthIn(max = 300.dp).verticalScroll(rememberScrollState())) { ShareMessage(pick, entry) }
                    }
                }
            }
        }
        val row = ui.onNodeWithTag("share-message")
        row
            .assertIsOff()
            .assert(hasText(author))
            .assert(hasText(entry.text))
            .performClick()
        row.assertIsOn()
        ui.runOnIdle { assertEquals(mapOf(entry.key to entry), flow.selected) }
    }

    @Test
    fun readingTheEndOfALongMessageCannotSelectItAndRevocationRemovesTheReader() {
        val text = "a".repeat(2047) + "👋" + "b".repeat(2048) + "distinct ending"
        val long = entry.copy(text = text, body = text)
        val allowed = mutableStateOf(true)
        val pick = TranscriptPick(listOf(long), flow, { allowed.value }) { true }
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.EN) {
                    Column(Modifier.widthIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                        if (pick.allowed()) ShareMessage(pick, long)
                    }
                }
            }
        }
        ui.onNodeWithText("Read full message").performScrollTo().performClick()
        ui.onNodeWithTag("share-reader").performScrollToIndex(transcriptTextRanges(text).lastIndex)
        ui.onNodeWithText("distinct ending", substring = true).assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(flow.selected.isEmpty())
            allowed.value = false
        }
        ui.onNodeWithTag("share-reader").assertDoesNotExist()
        ui.onNodeWithTag("share-message").assertDoesNotExist()
    }

    private class SavePicker :
        ActivityResultRegistry(),
        ActivityResultRegistryOwner {
        override val activityResultRegistry get() = this
        val requests = mutableListOf<Int>()

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            check(contract is ActivityResultContracts.CreateDocument)
            requests.add(requestCode)
        }
    }

    @Test
    fun simultaneousSaveTapsOpenOneFakePickerAndAnOldTapCannotSaveAfterHidingNames() {
        val picker = SavePicker()
        val selection = ExcerptSelection("Private", listOf(TranscriptRound(listOf(entry))))
        val zhResources =
            InstrumentationRegistry
                .getInstrumentation()
                .targetContext
                .forHermesLocale(HermesLocale.ZH_CN)
                .resources
        val excerpt =
            transcriptExcerpt(
                selection.title,
                selection.rounds,
                strings = TranscriptExcerptStrings.from(zhResources),
            )
        flow.format = TranscriptFormat.Markdown
        val result = PreparedTranscript(excerpt, flow.format, excerpt.markdown(), emptyList(), emptyList())
        flow.review(selection) { true }
        val approved = flow.outputFor(selection)
        try {
            ui.setContent {
                HermesTheme {
                    ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.EN) {
                        CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                            Column { TranscriptExportActions(result, approved) }
                        }
                    }
                }
            }

            fun action() =
                requireNotNull(
                    ui
                        .onNodeWithText("Save file")
                        .fetchSemanticsNode()
                        .config[SemanticsActions.OnClick]
                        .action,
                )
            val save = action()
            ui.runOnIdle {
                assertTrue(save())
                assertTrue(save())
                assertEquals(1, picker.requests.size)
                picker.dispatchResult(picker.requests.single(), Activity.RESULT_CANCELED, null)
            }
            val beforeHiding = action()
            ui.runOnIdle {
                flow.hideNames = true
                assertTrue(beforeHiding())
                assertEquals(1, picker.requests.size)
            }
            ui.onNodeWithText("Source changed. Review again.").assertExists()
        } finally {
            result.close()
        }
    }

    @Test
    fun onlyAnExplicitGroupReadMayFetchAndChangingLanguageAfterFailureCannotFetchAgain() {
        val calls = AtomicInteger()
        val image =
            TranscriptImage({ true }, fromGroup = true) {
                calls.incrementAndGet()
                throw ServiceReadDeferred(ServiceIssue.OFFLINE, null)
            }
        val attachment = entry.copy(text = "body", body = "body", files = listOf("photo.png"))
        val review = ExcerptSelection(null, listOf(TranscriptRound(listOf(attachment))))
        val locale = mutableStateOf(HermesLocale.EN)
        flow.format = TranscriptFormat.Picture
        flow.review(review) { true }
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = locale.value) {
                    Column(Modifier.widthIn(max = 320.dp)) {
                        TranscriptPreview(review, flow, { _, _ -> image }, flow.outputFor(review))
                    }
                }
            }
        }
        ui.onNodeWithText("Choose images").performScrollTo().performClick()
        ui.onNodeWithText("photo.png").performScrollTo().performClick()
        assertEquals(0, calls.get())
        ui.onNodeWithText("Load group images (1)").performClick()
        val offline = "Your phone is offline. Reconnect and try again."
        ui.waitUntil(timeoutMillis = 10_000) { ui.onAllNodesWithText(offline).fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle {
            assertEquals(1, calls.get())
            locale.value = HermesLocale.AR
        }
        val arContext = InstrumentationRegistry.getInstrumentation().targetContext.forHermesLocale(HermesLocale.AR)
        ui.onNodeWithText(arContext.getString(R.string.parity_guide_offline)).assertExists()
        assertEquals(1, calls.get())
        ui.onNodeWithText(arContext.getString(R.string.parity_action_retry)).performScrollTo().performClick()
        ui.waitUntil(timeoutMillis = 10_000) { calls.get() == 2 }
    }
}
