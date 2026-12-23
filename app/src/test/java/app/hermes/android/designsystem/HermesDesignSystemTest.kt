package app.hermes.android.designsystem

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.AccentSelection
import app.hermes.android.AccentSwatch
import app.hermes.android.CanonicalSkinDocument
import app.hermes.android.HermesCodeTextStyle
import app.hermes.android.SyntaxTokenKind
import app.hermes.android.ThemeColorTokens
import app.hermes.android.highlightCode
import app.hermes.android.importRawVsCodeThemeJson
import app.hermes.android.paletteFromScheme
import app.hermes.android.resolveCodeSyntaxColors
import app.hermes.android.resolveEditDiffPalette
import app.hermes.android.skin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesDesignSystemTest {
    @Test
    fun allFourThemePacksLightDarkAndThreeDarkBasesMeetWcagContrast() {
        assertEquals(4, HermesThemePack.entries.size)
        assertEquals(3, HermesDarkBase.entries.size)

        for (pack in HermesThemePack.entries) {
            val lightScheme =
                resolveHermesColorScheme(
                    context = null,
                    themePack = pack,
                    darkTheme = false,
                    darkBase = HermesDarkBase.PureBlack,
                )
            val lightSemantic =
                resolveHermesSemanticColors(
                    colorScheme = lightScheme,
                    isDark = false,
                    harmonizeWithPrimary = pack == HermesThemePack.Dynamic,
                )
            // Light mode must ignore darkBase overrides.
            assertNotEquals(Color(0xFF000000), lightScheme.surface)
            assertCoreContrastPairs(
                label = "${pack.name}/Light",
                scheme = lightScheme,
                semantic = lightSemantic,
            )

            for (darkBase in HermesDarkBase.entries) {
                val darkScheme =
                    resolveHermesColorScheme(
                        context = null,
                        themePack = pack,
                        darkTheme = true,
                        darkBase = darkBase,
                    )
                val darkSemantic =
                    resolveHermesSemanticColors(
                        colorScheme = darkScheme,
                        isDark = true,
                        harmonizeWithPrimary = pack == HermesThemePack.Dynamic,
                    )
                when (darkBase) {
                    HermesDarkBase.Standard -> {
                        assertNotEquals(Color(0xFF000000), darkScheme.surface)
                    }
                    HermesDarkBase.PureBlack -> {
                        assertEquals(Color(0xFF000000), darkScheme.surface)
                        assertEquals(Color(0xFF000000), darkScheme.surfaceContainerLowest)
                    }
                    HermesDarkBase.WarmBlack -> {
                        assertEquals(Color(0xFF0D0B09), darkScheme.surface)
                        assertEquals(Color(0xFF080605), darkScheme.surfaceContainerLowest)
                    }
                }
                assertCoreContrastPairs(
                    label = "${pack.name}/Dark/${darkBase.name}",
                    scheme = darkScheme,
                    semantic = darkSemantic,
                )
            }
        }

        // Dynamic contrast guardrail lifts low-contrast colors to >= 4.5:1.
        val liftedOnLight =
            ensureMinimumContrast(
                foreground = Color(0xFFB5C2D6),
                background = Color(0xFFF9F9F6),
                minContrast = 4.5,
            )
        assertTrue(contrastRatio(liftedOnLight, Color(0xFFF9F9F6)) >= 4.5)

        val liftedOnDark =
            ensureMinimumContrast(
                foreground = Color(0xFF283044),
                background = Color(0xFF101524),
                minContrast = 4.5,
            )
        assertTrue(contrastRatio(liftedOnDark, Color(0xFF101524)) >= 4.5)
    }

    private fun assertCoreContrastPairs(
        label: String,
        scheme: androidx.compose.material3.ColorScheme,
        semantic: HermesSemanticColors,
    ) {
        val pairs =
            listOf(
                "onSurface/surface" to (scheme.onSurface to scheme.surface),
                "onSurfaceVariant/surface" to (scheme.onSurfaceVariant to scheme.surface),
                "onPrimary/primary" to (scheme.onPrimary to scheme.primary),
                "primary/surface" to (scheme.primary to scheme.surface),
                "onPrimaryContainer/primaryContainer" to
                    (scheme.onPrimaryContainer to scheme.primaryContainer),
                "onSecondaryContainer/secondaryContainer" to
                    (scheme.onSecondaryContainer to scheme.secondaryContainer),
                "onWarningContainer/warningContainer" to
                    (semantic.onWarningContainer to semantic.warningContainer),
                "onSuccessContainer/successContainer" to
                    (semantic.onSuccessContainer to semantic.successContainer),
                "onErrorContainer/errorContainer" to
                    (scheme.onErrorContainer to scheme.errorContainer),
                "onDangerContainer/dangerContainer" to
                    (semantic.onDangerContainer to semantic.dangerContainer),
            )
        for ((pairName, pair) in pairs) {
            val ratio = contrastRatio(pair.first, pair.second)
            assertTrue(
                "$label $pairName contrast was $ratio (< 4.5)",
                ratio >= 4.5,
            )
        }
        assertTrue(
            "$label body text should meet AAA contrast (>= 14.0)",
            contrastRatio(scheme.onSurface, scheme.surface) >= 14.0,
        )
    }

    @Test
    fun lockedD05ThemePackSpecAcceptsOnlyNewFormatAndRejectsLegacyWithChineseMessage() {
        assertEquals("hermes-compose-theme-pack", HermesThemePackSpec.FORMAT_ID)
        assertEquals(1, HermesThemePackSpec.SPEC_VERSION)
        assertTrue(
            HermesThemePackSpec.validateFormat(
                format = HermesThemePackSpec.FORMAT_ID,
                specVersion = HermesThemePackSpec.SPEC_VERSION,
            ),
        )

        val valid = HermesThemePackSpec()
        assertEquals(HermesThemePackSpec.FORMAT_ID, valid.format)
        assertEquals(HermesThemePackSpec.SPEC_VERSION, valid.specVersion)
        assertEquals(HermesThemePack.Window, valid.themePack)

        val validPhoto =
            HermesThemePackSpec(
                wallpaperKind = HermesWallpaperKind.Photo,
                wallpaperSha256 = "a".repeat(64),
            )
        assertEquals("a".repeat(64), validPhoto.wallpaperSha256)

        // Legacy or unknown format IDs and mismatched versions must be cleanly rejected.
        val invalidCases =
            listOf(
                "hermes-mobile-theme" to 1,
                "legacy-theme-v1" to 1,
                "" to 1,
                null to 1,
                HermesThemePackSpec.FORMAT_ID to 0,
                HermesThemePackSpec.FORMAT_ID to 2,
                HermesThemePackSpec.FORMAT_ID to null,
            )
        for ((badFormat, badVersion) in invalidCases) {
            assertFalse(
                "Expected ($badFormat, $badVersion) to fail validateFormat()",
                HermesThemePackSpec.validateFormat(badFormat, badVersion),
            )
        }

        val legacyFormatError =
            runCatching {
                HermesThemePackSpec(format = "hermes-mobile-theme", specVersion = 1)
            }.exceptionOrNull()
        assertTrue(legacyFormatError is IllegalArgumentException)
        assertEquals(
            HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE,
            legacyFormatError?.message,
        )

        val wrongVersionError =
            runCatching {
                HermesThemePackSpec(format = HermesThemePackSpec.FORMAT_ID, specVersion = 2)
            }.exceptionOrNull()
        assertTrue(wrongVersionError is IllegalArgumentException)
        assertEquals(
            HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE,
            wrongVersionError?.message,
        )

        // Wallpaper area guard: cannot disable the last active area.
        val singleArea =
            HermesWallpaperAreasState(
                chat = true,
                messages = false,
                workbench = false,
                settings = false,
            )
        assertNull(singleArea.toggleOrNull(HermesWallpaperArea.Chat))
        assertNotNull(singleArea.toggleOrNull(HermesWallpaperArea.Settings))
    }

    @Test
    fun guidanceUsesTheCurrentAccentAndDoesNotCreateABackStackLayer() {
        assertEquals(WindowLightColorScheme.primary, WindowLightSemanticColors.guidanceAccent)
        assertFalse(HermesBackLayer.entries.any { it.name.contains("Coach") })
    }

    @Test
    fun lockedD04UsageModeUsesMinimalChineseCopyJiJian() {
        assertEquals(2, HermesUsageMode.entries.size)
        assertEquals("标准", HermesUsageMode.Standard.label)
        assertEquals("标准模式", HermesUsageMode.Standard.fullTitle)
        assertEquals("极简", HermesUsageMode.Minimal.label)
        assertEquals("极简模式", HermesUsageMode.Minimal.fullTitle)
        assertFalse(HermesUsageMode.Minimal.label.contains("精简"))
    }

    @Test
    fun iconRegistryIsNonEmptyUniqueAndCoversCoreSupplementalAndProductionIcons() {
        val icons = HermesIcon.entries
        assertTrue(icons.isNotEmpty())
        assertEquals(80, icons.size)

        val resNames = icons.map { it.resName }
        assertEquals("Duplicate resName found", icons.size, resNames.toSet().size)
        val keys = icons.map { it.prototypeKey }
        assertEquals("Duplicate prototypeKey found", icons.size, keys.toSet().size)

        for (icon in icons) {
            assertTrue("${icon.name} resName must start with ic_", icon.resName.startsWith("ic_"))
            assertEquals(icon.drawableName, icon.resName)
            assertNotEquals(0, icon.drawableRes)
            assertEquals(icon, HermesIcon.byPrototypeKey(icon.prototypeKey))
            assertEquals(icon, HermesIcon.byDrawableName(icon.resName))
        }

        val supplemental = icons.filter { it.origin == HermesIconOrigin.PrototypeSupplemental }
        assertEquals(
            setOf("ic_star_fill", "ic_keyboard", "ic_pause", "ic_lock", "ic_eye"),
            supplemental.map { it.resName }.toSet(),
        )

        val expectedCore =
            setOf(
                "ic_sidebar",
                "ic_add",
                "ic_more_horiz",
                "ic_arrow_back",
                "ic_session_search",
                "ic_session_search_clear",
                "ic_mic",
                "ic_send",
                "ic_stop",
                "ic_shield",
                "ic_sparkle",
                "ic_terminal",
            )
        val expectedProduction =
            setOf(
                "ic_account",
                "ic_brain",
                "ic_columns",
                "ic_fullscreen",
                "ic_hermes_foreground",
                "ic_inbox",
                "ic_listening",
                "ic_panels_vertical",
                "ic_paperclip",
                "ic_phone_assist_page",
                "ic_reply_copied",
                "ic_review",
                "ic_source",
                "ic_steering_wheel",
                "ic_translate",
                "ic_unstar",
            )
        val allResSet = resNames.toSet()
        assertTrue(allResSet.containsAll(expectedCore))
        assertTrue(allResSet.containsAll(expectedProduction))
    }

    @Test
    fun windowProfilesResolveAllFiveFormFactorsAndEnforceTwoThirdsBubbleCaps() {
        val narrow = resolveHermesWindowProfile(widthDp = 360, heightDp = 780)
        assertEquals(HermesWindowClass.Narrow360, narrow.windowClass)
        assertFalse(narrow.metrics.isLandscape)
        assertFalse(narrow.metrics.isSplitScreen)
        assertEquals(14.dp, narrow.metrics.feedHorizontalPadding)

        val standard = resolveHermesWindowProfile(widthDp = 390, heightDp = 844)
        assertEquals(HermesWindowClass.Standard390, standard.windowClass)
        assertEquals(18.dp, standard.metrics.feedHorizontalPadding)

        val large = resolveHermesWindowProfile(widthDp = 430, heightDp = 932)
        assertEquals(HermesWindowClass.Large430, large.windowClass)

        val landscape = resolveHermesWindowProfile(widthDp = 844, heightDp = 390)
        assertEquals(HermesWindowClass.Landscape, landscape.windowClass)
        assertTrue(landscape.metrics.isLandscape)
        assertTrue(landscape.metrics.isShortHeight)
        assertEquals(28.dp, landscape.metrics.cutoutLeftDp)
        assertEquals(12.dp, landscape.metrics.cutoutRightDp)
        assertTrue(landscape.metrics.drawerWidth <= 340.dp)

        val split =
            resolveHermesWindowProfile(
                widthDp = 360,
                heightDp = 420,
                isSplitScreen = true,
            )
        assertEquals(HermesWindowClass.SplitScreen, split.windowClass)
        assertTrue(split.metrics.isSplitScreen)
        assertTrue(split.metrics.isShortHeight)
        assertEquals(0.50f, split.metrics.promptDockMaxHeightFraction)

        val profiles = listOf(narrow, standard, large, landscape, split)
        for (profile in profiles) {
            val m = profile.metrics
            assertTrue(
                "${profile.windowClass} bubbleMaxWidth ${m.bubbleMaxWidth} out of 140..264dp",
                m.bubbleMaxWidth in 140.dp..264.dp,
            )
            assertTrue(
                "${profile.windowClass} bubbleMaxWidth exceeds 2/3 viewport",
                m.bubbleMaxWidth.value <= m.viewportWidthDp * (2f / 3f) + 0.01f,
            )
            assertTrue(
                "${profile.windowClass} bubbleMaxHeight below 110dp",
                m.bubbleMaxHeight >= 110.dp,
            )
            assertTrue(
                "${profile.windowClass} bubbleMaxHeight exceeds 2/3 viewport",
                m.bubbleMaxHeight.value <= m.viewportHeightDp * (2f / 3f) + 0.01f,
            )

            // Cross-check HermesBubbleBoundsSpec across expanded states.
            val spec = HermesBubbleBoundsSpec.Default
            val readingWidth =
                spec.targetWidth(
                    state = HermesBubbleState.Reading,
                    hostWidth = m.viewportWidthDp.dp,
                    textLength = 200,
                )
            assertTrue(readingWidth in 108.dp..264.dp)
            assertTrue(readingWidth.value <= m.viewportWidthDp * (2f / 3f) + 0.01f)
        }

        // Verify font scale damping and large-font flag.
        val largeFont = resolveHermesWindowProfile(widthDp = 360, heightDp = 780, fontScale = 1.45f)
        assertTrue(largeFont.metrics.isFontScaled)
        assertTrue(largeFont.metrics.isLargeFont)
        assertEquals(1.30f, largeFont.metrics.headScale, 0.001f)
        assertEquals(1.28f, largeFont.metrics.ctrlScale, 0.001f)
    }

    @Test
    fun middleEllipsisFilenamePreservesSimpleAndCompoundExtensions() {
        val shortName = "notes.xlsx"
        assertEquals(shortName, formatHermesMiddleEllipsisFilename(shortName, maxDisplayWeight = 26f))

        val longXlsx = "2026_Q4_Enterprise_Quarterly_Financial_Consolidation_Final_v12.xlsx"
        val formattedXlsx = formatHermesMiddleEllipsisFilename(longXlsx, maxDisplayWeight = 26f)
        assertTrue("Must keep .xlsx extension: $formattedXlsx", formattedXlsx.endsWith(".xlsx"))
        assertTrue("Must insert middle ellipsis: $formattedXlsx", formattedXlsx.contains("…"))
        assertTrue("Must shorten filename", formattedXlsx.length < longXlsx.length)
        assertTrue("Must preserve prefix", formattedXlsx.startsWith("2026"))

        val longTarGz = "hermes-android-diagnostics-release-20261222-build47.tar.gz"
        val tarParts = splitHermesFilename(longTarGz)
        assertEquals(".tar.gz", tarParts.extension)
        assertEquals("hermes-android-diagnostics-release-20261222-build47", tarParts.stem)

        val formattedTarGz = formatHermesMiddleEllipsisFilename(longTarGz, maxDisplayWeight = 24f)
        assertTrue(
            "Must keep compound .tar.gz extension: $formattedTarGz",
            formattedTarGz.endsWith(".tar.gz"),
        )
        assertTrue("Must insert ellipsis: $formattedTarGz", formattedTarGz.contains("…"))
        assertFalse(
            "Must not duplicate or drop .tar part: $formattedTarGz",
            formattedTarGz.endsWith("….gz"),
        )

        val cjkLong = "二零二六年第四季度移动端设计系统验收与完整对比报告最终归档.xlsx"
        val formattedCjk = formatHermesMiddleEllipsisFilename(cjkLong, maxDisplayWeight = 22f)
        assertTrue("CJK filename must keep .xlsx: $formattedCjk", formattedCjk.endsWith(".xlsx"))
        assertTrue("CJK filename must contain ellipsis: $formattedCjk", formattedCjk.contains("…"))
    }

    @Test
    fun singlePassCodeHighlightHasZeroLeakedMarkupTokensOnStringsContainingKeywords() {
        val syntax = WindowLightSemanticColors.codeSyntax
        val trickyLine =
            """@Immutable val tag: String = "class val tok-kw class=\"tok-str\" 42" // class val"""

        val highlighted = highlightHermesCodeLine(trickyLine, syntax)
        assertEquals(trickyLine, highlighted.text)
        assertFalse(highlighted.text.contains("<span"))
        assertFalse(highlighted.text.contains("</span>"))

        // Verify spans match exact token ranges and do not double-highlight keywords inside string.
        val spanStyles = highlighted.spanStyles
        val annStart = trickyLine.indexOf("@Immutable")
        val annSpan = spanStyles.firstOrNull { it.start == annStart }
        assertNotNull("Expected annotation span", annSpan)
        assertEquals(syntax.annotation, annSpan?.item?.color)

        val valStart = trickyLine.indexOf("val ")
        val valSpan = spanStyles.firstOrNull { it.start == valStart }
        assertNotNull("Expected keyword span for val", valSpan)
        assertEquals(syntax.keyword, valSpan?.item?.color)
        assertEquals(FontWeight.SemiBold, valSpan?.item?.fontWeight)

        val typeStart = trickyLine.indexOf("String")
        val typeSpan = spanStyles.firstOrNull { it.start == typeStart }
        assertNotNull("Expected type span for String", typeSpan)
        assertEquals(syntax.type, typeSpan?.item?.color)

        val strLiteral = "\"class val tok-kw class=\\\"tok-str\\\" 42\""
        val strStart = trickyLine.indexOf(strLiteral)
        val strEnd = strStart + strLiteral.length
        val strSpan = spanStyles.firstOrNull { it.start == strStart && it.end == strEnd }
        assertNotNull("Expected single contiguous string span", strSpan)
        assertEquals(syntax.string, strSpan?.item?.color)

        val nestedInsideString =
            spanStyles.filter { it.start > strStart && it.start < strEnd }
        assertTrue(
            "Keywords inside string literal must not be tokenized separately: $nestedInsideString",
            nestedInsideString.isEmpty(),
        )

        val commentStart = trickyLine.indexOf("// class val")
        val commentSpan = spanStyles.firstOrNull { it.start == commentStart }
        assertNotNull("Expected trailing comment span", commentSpan)
        assertEquals(syntax.comment, commentSpan?.item?.color)
        assertEquals(FontStyle.Italic, commentSpan?.item?.fontStyle)

        // Pure comment line should emit a single comment span without leaked tokens.
        val commentLine = "  // class Foo { val x = 1 }"
        val highlightedComment = highlightHermesCodeLine(commentLine, syntax)
        assertEquals(commentLine, highlightedComment.text)
        assertEquals(1, highlightedComment.spanStyles.size)
        val commentStyle = highlightedComment.spanStyles.single().item
        assertEquals(syntax.comment, commentStyle.color)
        assertEquals(FontStyle.Italic, commentStyle.fontStyle)
    }

    @Test
    fun resolveTopBackLayerLeavesTransientHintsOutsidePredictiveBack() {
        val expectedOrder =
            listOf(
                HermesBackLayer.ModalOrSheet,
                HermesBackLayer.Ime,
                HermesBackLayer.FloatingPopover,
                HermesBackLayer.InChatSearch,
                HermesBackLayer.InlineRewrite,
                HermesBackLayer.OpenDrawer,
                HermesBackLayer.Subpage,
                HermesBackLayer.ExitOrHome,
            )
        assertEquals(8, HermesBackLayer.entries.size)
        assertEquals(expectedOrder, HermesBackLayer.entries.sortedBy { it.priority })
        assertEquals((1..8).toList(), expectedOrder.map { it.priority })

        // Provide registrations in reversed order to verify priority sorting, not list order.
        val activeLayers = expectedOrder.toMutableSet()
        for (expectedTop in expectedOrder) {
            val registrations =
                expectedOrder.reversed().map { layer ->
                    HermesBackLayerRegistration(
                        layer = layer,
                        enabled = layer in activeLayers,
                        onUnwind = { true },
                    )
                }
            val top = resolveTopBackLayer(registrations)
            assertNotNull(top)
            assertEquals(expectedTop, top?.layer)
            activeLayers.remove(expectedTop)
        }

        val allDisabled =
            expectedOrder.map { layer ->
                HermesBackLayerRegistration(layer = layer, enabled = false, onUnwind = { true })
            }
        assertNull(resolveTopBackLayer(allDisabled))
        assertNull(resolveTopBackLayer(emptyList()))
    }

    @Test
    fun coachCardPlacementFlipsAboveBelowAndSideWithoutOverlappingTargetOrBounds() {
        val hostW = 390f
        val safeTop = 34f
        val safeBottom = 820f
        val clearance = 12f
        val margin = 12f
        val cardW = 316f
        val cardH = 140f

        // Target near top -> places Below with >= clearance gap and inside viewport.
        val topTarget = Rect(left = 20f, top = 56f, right = 180f, bottom = 104f)
        val belowResult =
            resolveHermesCoachCardPlacement(
                primaryRing = topTarget,
                cardWidthPx = cardW,
                cardHeightPx = cardH,
                hostWidthPx = hostW,
                safeTopPx = safeTop,
                safeBottomPx = safeBottom,
                clearancePx = clearance,
                horizontalMarginPx = margin,
                isLandscape = false,
            )
        assertEquals(HermesCoachPlacement.Below, belowResult.placement)
        assertFalse(belowResult.useCompact)
        assertTrue(belowResult.cardTopPx >= topTarget.bottom + clearance - 0.01f)
        assertTrue(belowResult.cardTopPx + cardH <= safeBottom + 0.01f)
        assertTrue(belowResult.cardLeftPx >= margin - 0.01f)
        assertTrue(belowResult.cardLeftPx + cardW <= hostW - margin + 0.01f)

        // Target near bottom (composer) -> flips cleanly Above with >= clearance gap.
        val bottomTarget = Rect(left = 16f, top = 720f, right = 374f, bottom = 790f)
        val aboveResult =
            resolveHermesCoachCardPlacement(
                primaryRing = bottomTarget,
                cardWidthPx = cardW,
                cardHeightPx = cardH,
                hostWidthPx = hostW,
                safeTopPx = safeTop,
                safeBottomPx = safeBottom,
                clearancePx = clearance,
                horizontalMarginPx = margin,
                isLandscape = false,
            )
        assertEquals(HermesCoachPlacement.Above, aboveResult.placement)
        assertFalse(aboveResult.useCompact)
        assertTrue(aboveResult.cardTopPx >= safeTop - 0.01f)
        assertTrue(aboveResult.cardTopPx + cardH <= bottomTarget.top - clearance + 0.01f)
        assertTrue(aboveResult.cardLeftPx >= margin - 0.01f)
        assertTrue(aboveResult.cardLeftPx + cardW <= hostW - margin + 0.01f)

        // Landscape short height where vertical space is tight -> places cleanly to End side.
        val landscapeTarget = Rect(left = 60f, top = 120f, right = 240f, bottom = 260f)
        val sideResult =
            resolveHermesCoachCardPlacement(
                primaryRing = landscapeTarget,
                cardWidthPx = 300f,
                cardHeightPx = 140f,
                hostWidthPx = 844f,
                safeTopPx = 22f,
                safeBottomPx = 376f,
                clearancePx = clearance,
                horizontalMarginPx = margin,
                isLandscape = true,
            )
        assertEquals(HermesCoachPlacement.End, sideResult.placement)
        assertTrue(sideResult.useCompact)
        assertTrue(sideResult.cardLeftPx >= landscapeTarget.right + clearance - 0.01f)
        assertTrue(sideResult.cardLeftPx + 300f <= 844f - margin + 0.01f)
        assertTrue(sideResult.cardTopPx >= 22f - 0.01f)
        assertTrue(sideResult.cardTopPx + 140f <= 376f + 0.01f)
    }

    @Test
    fun importedYaml42SlotsAndVsCodeColorsLandInSchemeSemanticSyntaxAndDiffPreviewWithWcagContrast() {
        val customLightMap =
            HermesThemePack.Window
                .skin(isDark = false)
                .toTokenMap()
                .toMutableMap()
                .apply {
                    put("bg_primary", "#F4F7FB")
                    put("bg_assistant_bubble", "#EAF0F8")
                    put("bg_selected", "#D3E2FA")
                    put("bg_code", "#E8EEF7")
                    put("text_primary", "#131B2E")
                    put("text_secondary", "#42506B")
                    put("text_muted", "#59657D")
                    put("text_inverse", "#F8FAFF")
                    put("text_code", "#162033")
                    put("text_link", "#0B57D0")
                    put("accent_primary", "#1A56DB")
                    put("accent_soft", "#D7E6FF")
                    put("status_success", "#137333")
                    put("status_success_bg", "#D6F5E0")
                    put("status_warning", "#9A5B00")
                    put("status_warning_bg", "#FFECC7")
                    put("status_error", "#B3261E")
                    put("status_error_bg", "#FADBD8")
                    put("status_info", "#00639B")
                    put("status_info_bg", "#D2EAFA")
                    put("syntax_keyword", "#7B1FA2")
                    put("syntax_string", "#156E3B")
                    put("syntax_number", "#9A4A00")
                    put("syntax_function", "#005E8A")
                    put("syntax_type", "#0B666A")
                    put("syntax_comment", "#58667B")
                    put("shadow_color", "#0D1526")
                }
        val customDarkMap =
            HermesThemePack.Window
                .skin(isDark = true)
                .toTokenMap()
                .toMutableMap()
                .apply {
                    put("bg_primary", "#111622")
                    put("bg_assistant_bubble", "#182032")
                    put("bg_selected", "#213354")
                    put("bg_code", "#0E1420")
                    put("text_primary", "#E8EEF9")
                    put("text_secondary", "#B6C3DA")
                    put("text_muted", "#90A0BD")
                    put("text_inverse", "#0F1420")
                    put("text_code", "#E4ECFA")
                    put("text_link", "#7AB8FF")
                    put("accent_primary", "#7CA8FF")
                    put("accent_soft", "#1E355E")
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
                    put("shadow_color", "#03050A")
                }
        assertEquals(42, customLightMap.size)
        assertEquals(42, customDarkMap.size)

        val skinSpec =
            CanonicalSkinDocument(
                name = "Oceanic 42",
                etag = "etag-42",
                lightColors = customLightMap,
                darkColors = customDarkMap,
                customCss = ".ignored { color: magenta; }",
            ).toThemeSpec()

        val (lightScheme, lightSemantic) = resolveHermesThemeColors(skinSpec, darkTheme = false)
        assertEquals(Color(0xFFF4F7FB), lightScheme.surface)
        assertEquals(Color(0xFFEAF0F8), lightScheme.surfaceContainerLow)
        assertEquals(Color(0xFFD7E6FF), lightScheme.primaryContainer)
        assertEquals(Color(0xFFD3E2FA), lightScheme.secondaryContainer)
        assertEquals(Color(0xFFD2EAFA), lightScheme.tertiaryContainer)
        assertEquals(Color(0xFFD6F5E0), lightSemantic.successContainer)
        assertEquals(Color(0xFFFFECC7), lightSemantic.warningContainer)
        assertEquals(Color(0xFFFADBD8), lightSemantic.dangerContainer)
        assertEquals(Color(0xFFD2EAFA), lightSemantic.infoContainer)
        assertEquals(Color(0xFFE8EEF7), lightSemantic.codeSyntax.container)
        assertEquals(Color(0xFF7B1FA2), lightSemantic.codeSyntax.keyword)
        assertEquals(Color(0xFF005E8A), lightSemantic.codeSyntax.function)

        val lightSyntax = resolveCodeSyntaxColors(lightScheme, lightSemantic, isDark = false, dynamicColor = false)
        assertEquals(lightSemantic.codeSyntax.container, lightSyntax.background)
        assertEquals(lightSemantic.codeSyntax.keyword, lightSyntax.keyword)
        assertEquals(lightSemantic.codeSyntax.string, lightSyntax.string)
        assertEquals(lightSemantic.codeSyntax.function, lightSyntax.function)
        assertNotEquals(Color(0xFFB53D1B), lightSyntax.keyword)

        val sampleCode = "fun greet(name: String) = \"hi \$name\" // 42"
        val highlighted = highlightCode(sampleCode, "kotlin", lightSyntax)
        val funSpan = highlighted.spanStyles.first { it.start == 0 }
        assertEquals(lightSyntax.keyword, funSpan.item.color)

        for (darkBase in HermesDarkBase.entries) {
            val darkSpec = skinSpec.copy(darkBase = darkBase)
            val (darkScheme, darkSemantic) = resolveHermesThemeColors(darkSpec, darkTheme = true)
            when (darkBase) {
                HermesDarkBase.Standard -> {
                    assertEquals(Color(0xFF111622), darkScheme.surface)
                    assertEquals(Color(0xFF182032), darkScheme.surfaceContainerLow)
                    assertEquals(Color(0xFF0E1420), darkSemantic.codeSyntax.container)
                }
                HermesDarkBase.PureBlack -> {
                    assertEquals(Color(0xFF000000), darkScheme.surface)
                    assertEquals(Color(0xFF0A0A0D), darkScheme.surfaceContainerLow)
                    assertEquals(Color(0xFF121318), darkSemantic.codeSyntax.container)
                }
                HermesDarkBase.WarmBlack -> {
                    assertEquals(Color(0xFF0D0B09), darkScheme.surface)
                    assertEquals(Color(0xFF161310), darkScheme.surfaceContainerLow)
                    assertEquals(Color(0xFF1E1A16), darkSemantic.codeSyntax.container)
                }
            }
            assertFullThemeReadability("Skin42/Dark/$darkBase", darkScheme, darkSemantic, isDark = true)
        }
        assertFullThemeReadability("Skin42/Light", lightScheme, lightSemantic, isDark = false)

        val vsCodeSpec =
            importRawVsCodeThemeJson(
                """
                {
                  "name": "Emerald Night",
                  "type": "dark",
                  "colors": {
                    "editor.background": "#10191C",
                    "editor.foreground": "#DCEFF2",
                    "sideBar.background": "#162328",
                    "button.background": "#34D399",
                    "editorWarning.foreground": "#FBBF24",
                    "editorError.foreground": "#FB7185",
                    "editorInfo.foreground": "#38BDF8"
                  },
                  "tokenColors": [
                    { "scope": "keyword", "settings": { "foreground": "#C084FC" } },
                    { "scope": "string", "settings": { "foreground": "#4ADE80" } },
                    { "scope": "entity.name.function", "settings": { "foreground": "#38BDF8" } }
                  ]
                }
                """.trimIndent(),
            )
        val (vsScheme, vsSemantic) = resolveHermesThemeColors(vsCodeSpec, darkTheme = true)
        val vsSyntax = resolveCodeSyntaxColors(vsScheme, vsSemantic, isDark = true, dynamicColor = false)
        assertEquals(vsSemantic.codeSyntax.keyword, vsSyntax.keyword)
        assertEquals(vsSemantic.codeSyntax.string, vsSyntax.string)
        assertEquals(vsSemantic.codeSyntax.function, vsSyntax.function)
        assertNotEquals(Color(0xFFF59670), vsSyntax.keyword)
        assertFullThemeReadability("VsCode/Dark", vsScheme, vsSemantic, isDark = true)
    }

    @Test
    fun extremeAccentsAndLowContrastCustomImportsStillMeetWcagAcrossModesAndDarkBases() {
        val adversarialSpecs =
            buildList {
                for (swatch in AccentSwatch.entries) {
                    add("Preset-${swatch.id}" to HermesThemePackSpec(accent = AccentSelection.Preset(swatch), tintBackground = true))
                    add("PresetNoTint-${swatch.id}" to HermesThemePackSpec(accent = AccentSelection.Preset(swatch), tintBackground = false))
                }
                add("YellowAccent" to HermesThemePackSpec(accent = AccentSelection.Custom("#FFF59D")))
                add("NearBlackAccent" to HermesThemePackSpec(accent = AccentSelection.Custom("#111827")))
                val lowContrastLight =
                    ThemeColorTokens.fromMap(
                        mapOf(
                            "bg_primary" to "#FFFFFF",
                            "bg_secondary" to "#F5F5F5",
                            "bg_assistant_bubble" to "#FAFAFA",
                            "bg_selected" to "#FFF3C4",
                            "bg_code" to "#F2F4F7",
                            "text_primary" to "#999999",
                            "text_secondary" to "#B0B0B0",
                            "text_code" to "#A8A8A8",
                            "text_link" to "#E8E040",
                            "accent_primary" to "#FFEE58",
                            "accent_on_primary" to "#FFFFFF",
                            "accent_soft" to "#444444",
                            "status_success" to "#B7E4C7",
                            "status_success_bg" to "#2D6A4F",
                            "status_warning" to "#FFE082",
                            "status_warning_bg" to "#FFF8E1",
                            "status_error" to "#FFCDD2",
                            "status_error_bg" to "#7F1D1D",
                            "status_info" to "#B3E5FC",
                            "status_info_bg" to "#E1F5FE",
                            "syntax_keyword" to "#D7CCC8",
                            "syntax_string" to "#C8E6C9",
                            "syntax_number" to "#FFF59D",
                            "syntax_function" to "#B3E5FC",
                            "syntax_type" to "#E1BEE7",
                            "syntax_comment" to "#E0E0E0",
                        ),
                        HermesThemePack.Window.skin(isDark = false),
                    )
                add("AdversarialLightImport" to HermesThemePackSpec(customLight = lowContrastLight))
            }

        for ((name, baseSpec) in adversarialSpecs) {
            val (lightScheme, lightSemantic) = resolveHermesThemeColors(baseSpec, darkTheme = false)
            assertFullThemeReadability("$name/Light", lightScheme, lightSemantic, isDark = false)

            for (darkBase in HermesDarkBase.entries) {
                val darkSpec = baseSpec.copy(darkBase = darkBase)
                val (darkScheme, darkSemantic) = resolveHermesThemeColors(darkSpec, darkTheme = true)
                assertFullThemeReadability("$name/Dark/$darkBase", darkScheme, darkSemantic, isDark = true)
            }
        }
    }

    @Test
    fun builtInPacksShareSingleCodeSyntaxMappingAndPreserveExistingStyleCompatibility() {
        for (pack in HermesThemePack.entries) {
            for (dark in listOf(false, true)) {
                val bases = if (dark) HermesDarkBase.entries else listOf(HermesDarkBase.Standard)
                for (darkBase in bases) {
                    val spec = HermesThemePackSpec(themePack = pack, darkBase = darkBase)
                    val (scheme, semantic) = resolveHermesThemeColors(spec, darkTheme = dark)
                    val syntax = resolveCodeSyntaxColors(scheme, semantic, isDark = dark, dynamicColor = false)
                    assertEquals(semantic.codeSyntax.container, syntax.background)
                    assertEquals(semantic.codeSyntax.keyword, syntax.keyword)
                    assertEquals(semantic.codeSyntax.string, syntax.string)
                    assertEquals(semantic.codeSyntax.number, syntax.number)
                    assertEquals(semantic.codeSyntax.type, syntax.type)
                    assertEquals(semantic.codeSyntax.function, syntax.function)
                    assertEquals(semantic.codeSyntax.comment, syntax.comment)
                    assertFullThemeReadability("${pack.name}/dark=$dark/$darkBase", scheme, semantic, isDark = dark)
                }
            }
        }

        // Window and Forest keywords must follow their own palette accents rather than hardcoded Paper terracotta.
        val (windowScheme, windowSemantic) =
            resolveHermesThemeColors(
                HermesThemePackSpec(themePack = HermesThemePack.Window),
                darkTheme = false,
            )
        val (forestScheme, forestSemantic) =
            resolveHermesThemeColors(
                HermesThemePackSpec(themePack = HermesThemePack.Forest),
                darkTheme = false,
            )
        val windowSyntax = resolveCodeSyntaxColors(windowScheme, windowSemantic, isDark = false)
        val forestSyntax = resolveCodeSyntaxColors(forestScheme, forestSemantic, isDark = false)
        assertNotEquals(windowSyntax.keyword, forestSyntax.keyword)
        assertNotEquals(Color(0xFFB53D1B), windowSyntax.keyword)
        assertNotEquals(Color(0xFFB53D1B), forestSyntax.keyword)

        // Existing reading/bubble/density/font/code text style compatibility under HermesThemePackSpec.
        assertEquals(FontFamily.Monospace, HermesCodeTextStyle.fontFamily)
        assertTrue(HermesCodeTextStyle.fontSize.value > 0f)
        for (readingSize in HermesReadingSize.entries) {
            for (fontMode in HermesFontFamilyMode.entries) {
                val styles = hermesTextStyles(readingSize, fontMode)
                assertEquals(fontMode.toFontFamily(), styles.messageBody.fontFamily)
                assertEquals(readingSize.baseMessageSp, styles.messageBody.fontSize.value, 0.01f)
            }
        }
        for (density in HermesDensity.entries) {
            for (shape in HermesBubbleShapeStyle.entries) {
                val spec = HermesThemePackSpec(density = density, bubbleShapeStyle = shape, botBubbleEnabled = true)
                val dimens = hermesDimens(spec.density, spec.bubbleShapeStyle)
                assertEquals(density, dimens.density)
                assertEquals(shape, dimens.bubbleShapeStyle)
                assertTrue(spec.botBubbleEnabled)
            }
        }
    }

    private fun assertFullThemeReadability(
        label: String,
        scheme: androidx.compose.material3.ColorScheme,
        semantic: HermesSemanticColors,
        isDark: Boolean,
    ) {
        val pairs =
            listOf(
                "onSurface/surface" to (scheme.onSurface to scheme.surface),
                "onSurface/surfaceContainerLow" to (scheme.onSurface to scheme.surfaceContainerLow),
                "onSurface/surfaceContainerHigh" to (scheme.onSurface to scheme.surfaceContainerHigh),
                "onSurfaceVariant/surface" to (scheme.onSurfaceVariant to scheme.surface),
                "primary/surface" to (scheme.primary to scheme.surface),
                "onPrimary/primary" to (scheme.onPrimary to scheme.primary),
                "onPrimaryContainer/primaryContainer" to (scheme.onPrimaryContainer to scheme.primaryContainer),
                "onSecondary/secondary" to (scheme.onSecondary to scheme.secondary),
                "onSecondaryContainer/secondaryContainer" to (scheme.onSecondaryContainer to scheme.secondaryContainer),
                "onTertiary/tertiary" to (scheme.onTertiary to scheme.tertiary),
                "onTertiaryContainer/tertiaryContainer" to (scheme.onTertiaryContainer to scheme.tertiaryContainer),
                "error/surface" to (scheme.error to scheme.surface),
                "onError/error" to (scheme.onError to scheme.error),
                "onErrorContainer/errorContainer" to (scheme.onErrorContainer to scheme.errorContainer),
                "inverseOnSurface/inverseSurface" to (scheme.inverseOnSurface to scheme.inverseSurface),
                "success/surface" to (semantic.success to scheme.surface),
                "onSuccess/success" to (semantic.onSuccess to semantic.success),
                "onSuccessContainer/successContainer" to (semantic.onSuccessContainer to semantic.successContainer),
                "warning/surface" to (semantic.warning to scheme.surface),
                "onWarning/warning" to (semantic.onWarning to semantic.warning),
                "onWarningContainer/warningContainer" to (semantic.onWarningContainer to semantic.warningContainer),
                "danger/surface" to (semantic.danger to scheme.surface),
                "onDanger/danger" to (semantic.onDanger to semantic.danger),
                "onDangerContainer/dangerContainer" to (semantic.onDangerContainer to semantic.dangerContainer),
                "info/surface" to (semantic.info to scheme.surface),
                "onInfo/info" to (semantic.onInfo to semantic.info),
                "onInfoContainer/infoContainer" to (semantic.onInfoContainer to semantic.infoContainer),
                "link/surface" to (semantic.link to scheme.surface),
                "offlineOnContainer/offlineContainer" to (semantic.offline.onContainer to semantic.offline.container),
                "interruptedOnContainer/interruptedContainer" to
                    (semantic.userInterrupted.onContainer to semantic.userInterrupted.container),
            )
        for ((pairName, pair) in pairs) {
            val ratio = contrastRatio(pair.first, pair.second)
            assertTrue("$label $pairName contrast was $ratio (< 4.5)", ratio >= 4.5)
        }

        val syntax = resolveCodeSyntaxColors(scheme, semantic, isDark = isDark)
        assertEquals(SyntaxTokenKind.entries.toSet(), syntax.allForegroundColors().keys)
        for ((kind, fg) in syntax.allForegroundColors()) {
            val ratio = contrastRatio(fg, syntax.background)
            assertTrue("$label syntax $kind contrast was $ratio (< 4.5)", ratio >= 4.5)
        }
        assertTrue(
            "$label lineNumber contrast was ${contrastRatio(semantic.codeSyntax.lineNumber, semantic.codeSyntax.container)} (< 3.0)",
            contrastRatio(semantic.codeSyntax.lineNumber, semantic.codeSyntax.container) >= 3.0,
        )

        val palette = paletteFromScheme(scheme, semantic, isDark)
        val diff = resolveEditDiffPalette(palette, semantic)
        assertEquals(semantic.codeSyntax.container, diff.baseBg)
        assertTrue("$label diff addedInk", contrastRatio(diff.addedInk, diff.addedBg) >= 4.5)
        assertTrue("$label diff removedInk", contrastRatio(diff.removedInk, diff.removedBg) >= 4.5)
        assertTrue("$label diff addedSymbolInk", contrastRatio(diff.addedSymbolInk, diff.addedBg) >= 4.5)
        assertTrue("$label diff removedSymbolInk", contrastRatio(diff.removedSymbolInk, diff.removedBg) >= 4.5)
        assertTrue("$label diff hunkInk", contrastRatio(diff.hunkInk, diff.hunkBg) >= 4.5)
        assertTrue("$label diff contextInk", contrastRatio(diff.contextInk, diff.baseBg) >= 4.5)
        assertEquals(scheme.surface.toArgb(), palette.bg.toArgb())
    }
}
