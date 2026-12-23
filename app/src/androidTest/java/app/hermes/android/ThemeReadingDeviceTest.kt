package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesBoundedCodeBlock
import app.hermes.android.designsystem.HermesBubbleShapeStyle
import app.hermes.android.designsystem.HermesDarkBase
import app.hermes.android.designsystem.HermesDensity
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesFontFamilyMode
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesReadingSize
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.contrastRatio
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ThemeReadingDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefsId = "theme-reading-${UUID.randomUUID()}"
    private val isolatedContext =
        object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences = target.getSharedPreferences("$prefsId-$name", mode)
        }

    @After
    fun tearDown() {
        target.deleteSharedPreferences("$prefsId-${HermesThemePreferences.PREFS_NAME}")
    }

    private fun importedDualModeSkinSpec(): HermesThemePackSpec {
        val light =
            HermesThemePack.Window
                .skin(isDark = false)
                .toTokenMap()
                .toMutableMap()
                .apply {
                    put("bg_primary", "#F4F8FB")
                    put("bg_assistant_bubble", "#EAF1F7")
                    put("bg_selected", "#D2E4FB")
                    put("bg_code", "#E4ECF5")
                    put("text_primary", "#141D2F")
                    put("text_secondary", "#42516B")
                    put("text_code", "#132033")
                    put("accent_primary", "#1652C5")
                    put("accent_soft", "#D5E5FF")
                    put("status_success", "#146C43")
                    put("status_success_bg", "#D4F3E2")
                    put("status_warning", "#8F5400")
                    put("status_warning_bg", "#FFEAC2")
                    put("status_error", "#B42318")
                    put("status_error_bg", "#FBD7D4")
                    put("status_info", "#006194")
                    put("status_info_bg", "#D1EAFB")
                    put("syntax_keyword", "#7A1FA2")
                    put("syntax_string", "#156E3B")
                    put("syntax_number", "#9A4A00")
                    put("syntax_function", "#005E8A")
                    put("syntax_type", "#0B666A")
                    put("syntax_comment", "#58667B")
                }
        val dark =
            HermesThemePack.Window
                .skin(isDark = true)
                .toTokenMap()
                .toMutableMap()
                .apply {
                    put("bg_primary", "#101724")
                    put("bg_assistant_bubble", "#172133")
                    put("bg_selected", "#21365A")
                    put("bg_code", "#0E1624")
                    put("text_primary", "#E9F0FA")
                    put("text_secondary", "#B6C5DB")
                    put("text_code", "#E4EEFA")
                    put("accent_primary", "#7EAEFF")
                    put("accent_soft", "#1D355C")
                    put("status_success", "#6CE09E")
                    put("status_success_bg", "#133B27")
                    put("status_warning", "#F7C86A")
                    put("status_warning_bg", "#47310A")
                    put("status_error", "#FF8F87")
                    put("status_error_bg", "#591A18")
                    put("status_info", "#6DD3FF")
                    put("status_info_bg", "#11374A")
                    put("syntax_keyword", "#D79EFF")
                    put("syntax_string", "#7DE2A8")
                    put("syntax_number", "#F5BE69")
                    put("syntax_function", "#6CC8FF")
                    put("syntax_type", "#72E2D1")
                    put("syntax_comment", "#92A3BD")
                }
        return CanonicalSkinDocument(
            name = "Reading Lab",
            etag = "reading-v1",
            lightColors = light,
            darkColors = dark,
        ).toThemeSpec()
    }

    @Test
    fun importedThemeColorsAndCodeSyntaxRenderReadablyAcrossLightDarkPureBlackAndDoubleFont() {
        val baseImported = importedDualModeSkinSpec()
        var activeSpec by mutableStateOf(baseImported.copy(themeMode = HermesThemeMode.Light))
        var systemFontScale by mutableStateOf(1.0f)

        var observedSurface = Color.Unspecified
        var observedPrimaryContainer = Color.Unspecified
        var observedOnPrimaryContainer = Color.Unspecified
        var observedSecondaryContainer = Color.Unspecified
        var observedOnSecondaryContainer = Color.Unspecified
        var observedTertiaryContainer = Color.Unspecified
        var observedOnTertiaryContainer = Color.Unspecified
        var observedCodeBg = Color.Unspecified
        var observedKeyword = Color.Unspecified
        var observedFunction = Color.Unspecified
        var observedDiff: EditDiffPalette? = null
        var observedMessageFontSp = 0f
        var observedReadingDensityScale = 0f

        ui.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, systemFontScale),
            ) {
                HermesTheme(spec = activeSpec) {
                    val scheme = MaterialTheme.colorScheme
                    val semantic = LocalHermesSemanticColors.current
                    val palette = LocalPalette.current
                    val textStyles = HermesDesign.textStyles
                    val diffColors = resolveEditDiffPalette(palette, semantic)
                    SideEffect {
                        observedSurface = scheme.surface
                        observedPrimaryContainer = scheme.primaryContainer
                        observedOnPrimaryContainer = scheme.onPrimaryContainer
                        observedSecondaryContainer = scheme.secondaryContainer
                        observedOnSecondaryContainer = scheme.onSecondaryContainer
                        observedTertiaryContainer = scheme.tertiaryContainer
                        observedOnTertiaryContainer = scheme.onTertiaryContainer
                        observedCodeBg = semantic.codeSyntax.container
                        observedKeyword = semantic.codeSyntax.keyword
                        observedFunction = semantic.codeSyntax.function
                        observedDiff = diffColors
                        observedMessageFontSp = textStyles.messageBody.fontSize.value
                    }
                    Column(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .background(scheme.surface)
                                .verticalScroll(rememberScrollState())
                                .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HermesStateBanner(
                            title = "弱网提示",
                            subtitle = "当前处于自定义主题与可读性检查",
                            tone = HermesStateTone.Warn,
                        )
                        HermesFilterChip(
                            label = "已选筛选",
                            selected = true,
                            onClick = {},
                            modifier = Modifier.testTag("selected-chip"),
                        )
                        HermesListRow(
                            title = "当前选中会话",
                            subtitle = "柔和选中容器测试",
                            selected = true,
                            onClick = {},
                            modifier = Modifier.testTag("selected-row"),
                        )
                        ReadingDensity {
                            val readingScale = LocalDensity.current.fontScale
                            SideEffect { observedReadingDensityScale = readingScale }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .background(scheme.primaryContainer, HermesDesign.dimens.radii.userBubbleShape)
                                            .padding(12.dp),
                                ) {
                                    Text(
                                        text = "用户气泡阅读样例",
                                        color = scheme.onPrimaryContainer,
                                        style = MaterialTheme.typography.bodyLarge,
                                    )
                                }
                                Box(Modifier.fillMaxWidth().testTag("fenced-code-host")) {
                                    AssistantFencedCode(
                                        p = palette,
                                        language = "kotlin",
                                        code = "fun render(name: String): String = \"hello \$name\" // 42",
                                    )
                                }
                                AssistantMessageBody(
                                    p = palette,
                                    source = "阅读正文段落。\n\n```kotlin\nval ready = true // ok\n```",
                                )
                                HermesBoundedCodeBlock(
                                    code = "val score: Int = 99 // bounded",
                                    language = "kotlin",
                                    onCopy = {},
                                    modifier = Modifier.testTag("bounded-code"),
                                )
                            }
                        }
                    }
                }
            }
        }

        val scenarios =
            listOf(
                Triple(
                    "Light-2x",
                    baseImported.copy(
                        themeMode = HermesThemeMode.Light,
                        readingSize = HermesReadingSize.Large,
                        fontFamilyMode = HermesFontFamilyMode.NotoSerif,
                        bubbleShapeStyle = HermesBubbleShapeStyle.Tail,
                        density = HermesDensity.Roomy,
                        botBubbleEnabled = true,
                        reduceMotion = true,
                    ),
                    2.0f,
                ),
                Triple(
                    "DarkStandard-2x",
                    baseImported.copy(
                        themeMode = HermesThemeMode.Dark,
                        darkBase = HermesDarkBase.Standard,
                        readingSize = HermesReadingSize.Standard,
                        reduceMotion = true,
                    ),
                    2.0f,
                ),
                Triple(
                    "DarkPureBlack-2x",
                    baseImported.copy(
                        themeMode = HermesThemeMode.Dark,
                        darkBase = HermesDarkBase.PureBlack,
                        readingSize = HermesReadingSize.Large,
                        reduceMotion = true,
                    ),
                    2.0f,
                ),
            )

        for ((label, spec, scale) in scenarios) {
            ui.runOnIdle {
                systemFontScale = scale
                activeSpec = spec
            }
            ui.onNodeWithText("弱网提示").performScrollTo().assertIsDisplayed()
            ui
                .onNodeWithTag("selected-chip")
                .performScrollTo()
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)
            ui
                .onNodeWithTag("selected-row")
                .performScrollTo()
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)
            ui.onNodeWithText("用户气泡阅读样例").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("阅读正文段落。").performScrollTo().assertIsDisplayed()
            ui.onNodeWithTag("fenced-code-host").performScrollTo().assertIsDisplayed()
            ui.onNodeWithTag("bounded-code").performScrollTo().assertIsDisplayed()
            assertTrue(ui.onAllNodesWithContentDescription("复制代码").fetchSemanticsNodes().size >= 2)

            val codeBitmap = ui.onNodeWithTag("fenced-code-host").captureToImage().asAndroidBitmap()
            val samplePixel =
                try {
                    codeBitmap.getPixel((codeBitmap.width / 4).coerceAtLeast(2), 2)
                } finally {
                    codeBitmap.recycle()
                }

            ui.runOnIdle {
                assertEquals("$label code block should paint semantic code container", observedCodeBg.toArgb(), samplePixel)
                assertTrue("$label onPrimaryContainer", contrastRatio(observedOnPrimaryContainer, observedPrimaryContainer) >= 4.5)
                assertTrue("$label onSecondaryContainer", contrastRatio(observedOnSecondaryContainer, observedSecondaryContainer) >= 4.5)
                assertTrue("$label onTertiaryContainer", contrastRatio(observedOnTertiaryContainer, observedTertiaryContainer) >= 4.5)
                assertTrue("$label keyword on codeBg", contrastRatio(observedKeyword, observedCodeBg) >= 4.5)
                assertTrue("$label function on codeBg", contrastRatio(observedFunction, observedCodeBg) >= 4.5)
                assertNotEquals("$label must not fall back to hardcoded Paper keyword", Color(0xFFB53D1B), observedKeyword)
                assertNotEquals("$label must not fall back to hardcoded Paper dark keyword", Color(0xFFF59670), observedKeyword)

                val diff = requireNotNull(observedDiff)
                assertEquals(observedCodeBg, diff.baseBg)
                assertTrue("$label diff added", contrastRatio(diff.addedInk, diff.addedBg) >= 4.5)
                assertTrue("$label diff removed", contrastRatio(diff.removedInk, diff.removedBg) >= 4.5)
                assertTrue("$label diff hunk", contrastRatio(diff.hunkInk, diff.hunkBg) >= 4.5)
                assertTrue("$label diff context", contrastRatio(diff.contextInk, diff.baseBg) >= 4.5)

                // ReadingDensity scales density once while messageBody stays on its discrete readingSize step.
                assertEquals(spec.readingSize.baseMessageSp, observedMessageFontSp, 0.01f)
                assertEquals(scale * spec.readingSize.factor, observedReadingDensityScale, 0.01f)

                if (spec.themeMode == HermesThemeMode.Dark && spec.darkBase == HermesDarkBase.PureBlack) {
                    assertEquals(Color(0xFF000000), observedSurface)
                    assertEquals(Color(0xFF121318), observedCodeBg)
                }
            }
        }
    }

    @Test
    fun legacyUnsupportedThemePackIsRejectedAndIconIdentityRemainsUnified() {
        assertEquals(HermesIcon.Copy, AppIconName.Copy.glyph)
        assertEquals(HermesIcon.Fullscreen, AppIconName.Fullscreen.glyph)

        val preferences = HermesThemePreferences.create(isolatedContext)
        val initial = HermesThemePackSpec(themePack = HermesThemePack.Forest, themeMode = HermesThemeMode.Dark)
        assertTrue(preferences.useAppearance(initial))

        val legacyManifest =
            JSONObject()
                .put("format", "hermes-mobile-theme")
                .put("version", 1)
                .toString()
        val error = runCatching { importThemePackFromBytes("legacy.json", legacyManifest.encodeToByteArray()) }.exceptionOrNull()
        assertEquals(HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE, error?.message)
        assertEquals(initial, HermesThemePreferences.create(isolatedContext).config)
    }
}
