package app.hermes.android.designsystem

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
    fun lockedD06SetupWizardStepIsStrictlyTwoStepsEndingWithStartUsing() {
        val steps = HermesSetupWizardStep.entries
        assertEquals(2, steps.size)

        val step1 = steps[0]
        assertEquals(HermesSetupWizardStep.ConnectionAndModel, step1)
        assertEquals(1, step1.stepNumber)
        assertEquals(2, step1.totalSteps)
        assertEquals("下一步", step1.primaryActionLabel)

        val step2 = steps[1]
        assertEquals(HermesSetupWizardStep.BotAndAppearance, step2)
        assertEquals(2, step2.stepNumber)
        assertEquals(2, step2.totalSteps)
        assertEquals("开始使用", step2.primaryActionLabel)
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
        assertEquals(79, icons.size)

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
    fun resolveTopBackLayerFollowsExactNineLayerPredictiveBackOrder() {
        val expectedOrder =
            listOf(
                HermesBackLayer.ModalOrSheet,
                HermesBackLayer.Ime,
                HermesBackLayer.FloatingPopover,
                HermesBackLayer.InChatSearch,
                HermesBackLayer.OnboardingCoachMark,
                HermesBackLayer.InlineRewrite,
                HermesBackLayer.OpenDrawer,
                HermesBackLayer.Subpage,
                HermesBackLayer.ExitOrHome,
            )
        assertEquals(9, HermesBackLayer.entries.size)
        assertEquals(expectedOrder, HermesBackLayer.entries.sortedBy { it.priority })
        assertEquals((1..9).toList(), expectedOrder.map { it.priority })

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
}
