package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class GuideExampleDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test-guide-examples-" + UUID.randomUUID()
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val guide = OnboardingStore(prefs, "synthetic")
    private var opening by mutableStateOf(0)
    private var issue by mutableStateOf<String?>(null)
    private var fail = false
    private val session = SessionState("synthetic").apply { botProfile = "alpha" }
    private var grant: Long? = 8L
    private var destination by mutableStateOf(ExampleDestination(session, 3, "alpha", grant))
    private var label by mutableStateOf("资料助手")
    private val failure = "未能保存草稿。请检查手机存储后重试。"
    private val attempts = mutableListOf<String>()
    private val drafts = mutableListOf<String>()

    @After
    fun cleanup() {
        context.deleteSharedPreferences(name)
    }

    private fun mount() {
        ui.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val scale = minOf(constraints.maxWidth / 340f, constraints.maxHeight / 480f)
                CompositionLocalProvider(LocalInterfacePreferences provides prefs, LocalDensity provides Density(scale, 1.6f)) {
                    HermesTheme {
                        Box(Modifier.size(330.dp, 448.dp)) {
                            key(opening) {
                                OnboardingFlowScreen(
                                    store = guide,
                                    activeBot = label,
                                    availableBots = listOf("alpha" to label),
                                    exampleDestination = destination,
                                    exampleIssue = issue,
                                    onUseExample = {
                                        attempts += it
                                        val rejection = destination.rejection(session, 3, "alpha", grant, true)
                                        when {
                                            rejection != null -> rejection
                                            fail -> failure
                                            else -> {
                                                drafts += it
                                                null
                                            }
                                        }
                                    },
                                    onSelectBot = { error("Unexpected switch") },
                                    onManageBot = { error("Unexpected settings") },
                                    onOpen = { error("Unexpected navigation") },
                                    onSwitchServer = { error("Unexpected switch") },
                                    onRefreshBots = { error("Unexpected refresh") },
                                    onReadProgress = null,
                                    onClose = { error("Unexpected dismissal") },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun expand() {
        ui.onNodeWithText("试用对话示例").performScrollTo().performClick()
    }

    private fun button(idea: OnboardingStarterIdea) = ui.onNodeWithContentDescription("将「${idea.title}」加入${label}的草稿")

    private fun announcement(message: String) =
        ui.onNode(
            hasText(message) and SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            useUnmergedTree = true,
        )

    @Test
    fun eachNamedActionAddsOnlyItsOwnExampleAndConsumesTheOpening() {
        mount()
        val ideas = OnboardingDefaults.starterIdeas
        assertEquals(4, ideas.size)
        for ((index, idea) in ideas.withIndex()) {
            if (index > 0) ui.runOnIdle { opening++ }
            expand()
            ui.runOnIdle { assertEquals(index, attempts.size) }
            val action = button(idea).performScrollTo().assertIsDisplayed()
            val node = action.fetchSemanticsNode()
            val minimum = with(node.layoutInfo.density) { 48.dp.roundToPx() }
            assertTrue(node.size.width >= minimum && node.size.height >= minimum)
            action
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .assertHasClickAction()
                .assertIsEnabled()
                .performClick()
            for (other in ideas) button(other).assertIsNotEnabled()
            ui.runOnIdle {
                assertEquals(ideas.take(index + 1).map { it.prompt }, drafts)
                assertEquals(drafts, attempts)
            }
        }
    }

    @Test
    fun failedLastExampleIsVisibleAndRetryableWithoutScrollingBackToTheFirst() {
        fail = true
        mount()
        expand()
        val last = OnboardingDefaults.starterIdeas.last()
        val retry = button(last).performScrollTo()
        retry.performClick()
        ui.waitForIdle()
        ui.onNodeWithText(failure).assertIsDisplayed()
        val previous = announcement(failure).assertIsDisplayed().fetchSemanticsNode().id
        retry.assertIsDisplayed().assertIsEnabled().performClick()
        val repeated = announcement(failure).assertIsDisplayed().fetchSemanticsNode().id
        assertNotEquals(previous, repeated)
        retry.assertIsDisplayed().assertIsEnabled()
        ui.runOnIdle {
            assertEquals(List(2) { last.prompt }, attempts)
            assertEquals(emptyList<String>(), drafts)
            fail = false
        }
        retry.performClick()
        ui.onNodeWithText(failure).assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(List(3) { last.prompt }, attempts)
            assertEquals(listOf(last.prompt), drafts)
        }
    }

    @Test
    fun changingALabelNeverRearmsTheSameDestinationButASeparateOpeningCanHaveTheSameName() {
        mount()
        expand()
        val idea = OnboardingDefaults.starterIdeas.first()
        button(idea).performScrollTo().performClick()
        ui.runOnIdle { label = "同名助手" }
        button(idea).assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(listOf(idea.prompt), drafts)
            grant = 9L
            destination = ExampleDestination(session, 3, "alpha", grant)
        }
        button(idea).assertIsEnabled()
        ui.runOnIdle { assertEquals(listOf(idea.prompt), attempts) }
    }

    @Test
    fun aRevocationAfterRenderingIsRecheckedAtTheTapWithoutChangingTheDraft() {
        mount()
        expand()
        val idea = OnboardingDefaults.starterIdeas.last()
        val button = button(idea).performScrollTo().assertIsEnabled()
        // Deliberately leave exampleIssue null. No recomposition hides the old button for us.
        ui.runOnIdle { grant = null }
        button.performClick()
        announcement("对话或权限已变更。请重新打开使用指南。").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf(idea.prompt), attempts)
            assertTrue(drafts.isEmpty())
            assertEquals("", session.input)
        }
    }

    @Test
    fun aLostDestinationSupersedesTheOldRetryAndDoesNotAddADraft() {
        fail = true
        mount()
        expand()
        val idea = OnboardingDefaults.starterIdeas.last()
        button(idea).performScrollTo().performClick()
        ui.onNodeWithText(failure).assertIsDisplayed()
        val changed = "对话或权限已变更。请重新打开使用指南。"
        ui.runOnIdle { issue = changed }
        ui.onNodeWithText(changed).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(failure).assertDoesNotExist()
        for (other in OnboardingDefaults.starterIdeas) button(other).assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf(idea.prompt), attempts)
            assertEquals(emptyList<String>(), drafts)
        }
    }
}
