package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesDarkBase
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.LocalHermesSemanticColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DesignIntegrationDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Optional captures contain only this test's synthetic UI, never a signed-in activity. */
    private fun review(
        tag: String,
        name: String,
    ): Bitmap {
        val bitmap = ui.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        if (InstrumentationRegistry.getArguments().getString("designSnapshots") == "true") {
            val dir = File(context.cacheDir, "design-review").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        return bitmap
    }

    @Test
    fun liveChatPreviewSharesApplicationThemeAcrossColorSourcesModesAndLargeText() {
        var config by mutableStateOf(HermesThemePackSpec(themeMode = HermesThemeMode.Light))
        var scale by mutableStateOf(1f)
        var observedScale = 0f
        var surface = 0
        var background = 0
        var semanticMatches = false
        var reduced = false
        var viewport = 0
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                HermesTheme(config) {
                    val scheme = MaterialTheme.colorScheme
                    val metrics = HermesDesign.windowProfile.metrics
                    val palette = LocalPalette.current
                    val statuses = LocalHermesSemanticColors.current
                    val design = HermesDesign.semanticColors
                    val motion = HermesDesign.reducedMotion
                    SideEffect {
                        surface = scheme.surface.toArgb()
                        background = palette.bg.toArgb()
                        semanticMatches = statuses === design && palette.danger == design.danger && palette.success == design.success
                        observedScale = metrics.fontScale
                        viewport = metrics.viewportWidthDp
                        reduced = motion
                    }
                    Box(
                        Modifier
                            .fillMaxSize()
                            .testTag("sample-frame")
                            .background(scheme.surface)
                            .verticalScroll(rememberScrollState())
                            .padding(HermesDesign.dimens.spacing.lg),
                    ) {
                        AppearanceChatPreview(appearance = config)
                    }
                }
            }
        }
        val colors = mutableSetOf<Int>()
        for (source in HermesThemePack.entries) {
            for (dark in listOf(false, true)) {
                val next =
                    HermesThemePackSpec(
                        themePack = source,
                        themeMode = if (dark) HermesThemeMode.Dark else HermesThemeMode.Light,
                        reduceMotion = true,
                        botBubbleEnabled = dark,
                        darkBase = if (dark && source == HermesThemePack.Forest) HermesDarkBase.PureBlack else HermesDarkBase.Standard,
                    )
                ui.runOnIdle {
                    scale = if (dark) 1.6f else 1f
                    config = next
                }
                ui.onNodeWithText("周末想去江边走走。").assertIsDisplayed()
                val expected = next.resolveColorScheme(dark, context)
                val rendered = review("sample-frame", "preview-${source.name}-${next.themeMode.name}")
                assertEquals(expected.surface.toArgb(), rendered.getPixel(2, 2))
                colors += rendered.getPixel(2, 2)
                ui.runOnIdle {
                    assertEquals(expected.surface.toArgb(), surface)
                    assertEquals(surface, background)
                    assertTrue(semanticMatches)
                    assertTrue(reduced)
                    assertTrue(viewport > 0)
                    assertEquals(scale, observedScale, 0.01f)
                }
            }
        }
        assertTrue(colors.size >= 4)
    }

    @Test
    fun manualHelpRoutesOnlyExplicitChoicesAndAddsAnExampleOnce() {
        val name = "manual-help-${UUID.randomUUID()}"
        val store = OnboardingStore(context.getSharedPreferences(name, Context.MODE_PRIVATE), "synthetic")
        val destinations = mutableListOf<ParityRoute>()
        val drafts = mutableListOf<String>()
        var chosen: String? = null
        var managed = 0
        var switches = 0
        var readProgress = 0
        var failOnce = true
        try {
            ui.setContent {
                HermesTheme {
                    Box(Modifier.fillMaxSize().testTag("help-frame")) {
                        OnboardingFlowScreen(
                            store = store,
                            activeBot = "资料助手",
                            availableBots = listOf("alpha" to "资料助手", "beta" to "出行助手"),
                            exampleIssue = null,
                            onUseExample = {
                                if (failOnce) {
                                    failOnce = false
                                    R.string.parity_guide_save_draft
                                } else {
                                    drafts.add(it)
                                    null
                                }
                            },
                            onSelectBot = {
                                chosen = it
                                true
                            },
                            onManageBot = {
                                managed++
                                null
                            },
                            onOpen = { destinations += it },
                            onSwitchServer = { switches++ },
                            onRefreshBots = { error("No implicit reads") },
                            onReadProgress = {
                                readProgress++
                                R.string.parity_guide_desktop_running
                            },
                            onClose = {},
                        )
                    }
                }
            }
            ui.onNodeWithTag("usage-help").assertIsDisplayed()
            review("help-frame", "usage-help")
            ui.onNodeWithText("第 1 / 2 步").assertDoesNotExist()
            assertTrue(drafts.isEmpty())
            assertTrue(destinations.isEmpty())
            assertEquals(0, readProgress)
            ui.onNodeWithText("配置 AI 服务商与密钥").performScrollTo().performClick()
            ui.onNodeWithText("管理助手和默认模型").performScrollTo().performClick()
            ui.onNodeWithText("手机数据权限").performScrollTo().performClick()
            ui.onNodeWithText("选择主题").performScrollTo().performClick()
            ui.onNodeWithText("切换运行方式或服务器").performScrollTo().performClick()
            ui.onNodeWithText("选择助手开始对话").performScrollTo().performClick()
            ui.onNodeWithText("出行助手").performScrollTo().performClick()
            ui.onNodeWithText("试用对话示例").performScrollTo().performClick()
            val zhContext = context.forHermesLocale(HermesLocale.ZH_CN)
            for (idea in OnboardingDefaults.starterIdeas) {
                ui
                    .onNodeWithTag("use-example-${idea.id}")
                    .assertHasClickAction()
                    .assertContentDescriptionEquals("将「${zhContext.getString(idea.titleRes)}」加入资料助手的草稿")
            }
            val example = ui.onNodeWithTag("use-example-plan_day")
            example.performScrollTo().performClick()
            ui.onNodeWithText("未能保存草稿。请检查手机存储后重试。").performScrollTo().assertIsDisplayed()
            assertTrue(drafts.isEmpty())
            example.performScrollTo().performClick()
            ui.onNodeWithText("查看桌面端引导状态").performScrollTo().performClick()
            ui.onNodeWithText("桌面端引导进行中。").performScrollTo().assertIsDisplayed()
            ui.runOnIdle {
                assertEquals("beta", chosen)
                assertEquals(1, managed)
                assertEquals(1, switches)
                assertEquals(1, readProgress)
                assertEquals(
                    listOf(zhContext.getString(OnboardingDefaults.starterIdeas.first().promptRes)),
                    drafts,
                )
                assertEquals(listOf(ParityRoute.Providers, ParityRoute.MobileGrants, ParityRoute.ThemeGallery), destinations)
                assertTrue(
                    store.state.value.seenCueIds
                        .isEmpty(),
                )
            }
        } finally {
            context.deleteSharedPreferences(name)
        }
    }
}
